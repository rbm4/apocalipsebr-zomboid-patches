package cloud.apocalipse.pz.agent.features.npc;

import zombie.core.raknet.UdpConnection;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.characters.NetworkPlayerVariables;
import zombie.network.GameServer;
import zombie.network.PacketTypes;
import zombie.network.packets.INetworkPacket;
import zombie.network.packets.hit.ZombieHitPlayerPacket;
import zombie.network.packets.character.PlayerPacketReliable;
import zombie.network.chat.ChatServer;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementModifiers.Animation;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanMovement.Gait;

/** Vanilla player packets for server-owned human NPCs. */
final class ServerHumanTransport {
    record MovementPresentation(boolean running, boolean sprinting, Animation animation, long retryAt) { }
    private static final long STATE_RETRY_NANOS = ServerHumanFactory.UPDATE_NANOS;
    record Equipment(int primary,int secondary,int condition,int ammo,boolean chambered,boolean jammed,
            boolean containsClip) { }
    private ServerHumanTransport() {
    }

    /** Send the native client presentation after the authoritative contact has been applied once. */
    static void bite(ServerHuman human,IsoZombie attacker,String reaction){
        if(human.viewers.isEmpty())return;
        var direction=attacker.getHitDir();
        direction.set(human.player.getX()-attacker.getX(),human.player.getY()-attacker.getY());
        direction.normalize();
        var packet=new ZombieHitPlayerPacket();
        packet.set(attacker,human.player,true,reaction,-1);
        for(var viewer:human.viewers)if(human.isRelevant(viewer))packet.sendToClient(PacketTypes.PacketType.ZombieHitPlayer,viewer);
    }

    static void announce(ServerHuman human, UdpConnection connection) {
        long now = System.nanoTime();
        if (human.light != null) {
            human.light.tick(human.viewers, zombie.GameTime.getInstance().getTimeOfDay(), now);
        }
        GameServer.sendPlayerConnected(human.player, connection);
        human.viewers.add(connection);
        if (human.light != null) human.light.announced(connection, now);
        human.equipmentPresentation.remove(connection);
        equipment(human,connection);
        if (human.companionReloadPresentation) sendReload(human, connection, true);
        if(human.aiming)new ServerHumanAimPacket(human,true).sendToClient(PacketTypes.PacketType.State,connection);
        var vehicle = human.player.getVehicle();
        if (vehicle != null) vehicleSeat(human, connection, vehicle, vehicle.getSeat(human.player), true);
        human.movementPresentation.remove(connection);
        movementPresentation(human, connection, human.movement.snapshot(), now);
        // Also clear a previously interrupted emote when a known client reloads.
        emote(human, connection, human.emote != null);
        human.movement.announceTraversal(connection);
        human.actuator.announceCorpseDrag(connection);
        if(human.healing!=null)human.healing.requestAnnouncement(connection);
        if(human.seating!=null)human.seating.transport.announce(connection);
    }

    static void vehicleSeat(ServerHuman human, UdpConnection viewer, zombie.vehicles.BaseVehicle car, int seat,
                            boolean entering) {
        if (seat < 0 || !human.isRelevant(viewer)) return;
        zombie.network.packets.INetworkPacket.send(viewer,
                entering ? PacketTypes.PacketType.VehicleEnter : PacketTypes.PacketType.VehicleExit, car, human.player, seat);
    }

    static void idle(ServerHuman human, UdpConnection connection) {
        if(human.seating!=null&&!human.seating.transport.movementAllowed(connection))return;
        var motion = human.movement.snapshot();
        movementPresentation(human, connection, motion, System.nanoTime());
        movementPacket(human, motion).sendToClient(PacketTypes.PacketType.PlayerUpdateReliable, connection);
    }

    /** Factory-owner thread only. Capture once, send synchronously, retain no actor snapshot. */
    static void movement(ServerHuman human) {
        PlayerPacketReliable packet = null;
        ServerHumanMovement.Snapshot motion = null;
        long now = System.nanoTime();
        for (var viewer : human.viewers) {
            if (!human.isRelevant(viewer)) continue;
            if(human.seating!=null&&!human.seating.transport.movementAllowed(viewer))continue;
            if (packet == null) {
                motion = human.movement.snapshot();
                packet = movementPacket(human, motion);
            }
            movementPresentation(human, viewer, motion, now);
            packet.sendToClient(PacketTypes.PacketType.PlayerUpdateReliable, viewer);
        }
    }

    /** One native position publication at a seating boundary; never mutates the actor for a viewer. */
    static void seatingPosition(ServerHuman human,UdpConnection viewer,cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Position point){
        var motion=human.movement.snapshot();
        var snapshot=new ServerHumanMovement.Snapshot(point.x(),point.y(),point.z(),human.player.getDirectionAngleRadians(),
            human.player.getDirectionAngleRadians(),ServerHumanMovement.Gait.IDLE,0,0,motion.animation());
        movementPresentation(human, viewer, snapshot, System.nanoTime());
        movementPacket(human,snapshot).sendToClient(PacketTypes.PacketType.PlayerUpdateReliable,viewer);
    }

    private static PlayerPacketReliable movementPacket(ServerHuman human, ServerHumanMovement.Snapshot motion) {
        PlayerPacketReliable packet = new PlayerPacketReliable();
        packet.player.set(human.player);
        // Native prediction, clipped to a collision-checked straight segment.
        packet.prediction.type = 0;
        packet.prediction.x = motion.x();
        packet.prediction.y = motion.y();
        packet.prediction.z = motion.z();
        packet.prediction.direction = motion.facing();
        int predictionUnits = motion.predictionUnits();
        if (predictionUnits > 0) {
            packet.prediction.type = 1;
            packet.prediction.moveDirection = motion.travelDirection();
            packet.prediction.speed = motion.speed();
            packet.prediction.distance = (byte)predictionUnits;
        }
        packet.prediction.position.set(packet.prediction.x, packet.prediction.y, packet.prediction.z);
        packet.hitVehicleId.set(null);
        // The native movement flag drives client walking; god mode travels in ConnectedPlayer.
        packet.booleanVariables = motion.moving()
            ? (short)(1 << NetworkPlayerVariables.Flags.hasDeferredMovement.ordinal()) : 0;
        if (motion.gait() == ServerHumanMovement.Gait.RUN)
            packet.booleanVariables |= (short)(1 << NetworkPlayerVariables.Flags.isRunning.ordinal());
        if (motion.gait() == ServerHumanMovement.Gait.SPRINT)
            packet.booleanVariables |= (short)(1 << NetworkPlayerVariables.Flags.isSprinting.ordinal());
        if (motion.animation().sneaking())
            packet.booleanVariables |= (short)(1 << NetworkPlayerVariables.Flags.isSneaking.ordinal());
        // Every movement update replaces these native flags on the receiving player.
        // Omitting continuation makes the client lay down an otherwise valid grapple.
        if (human.player.isDoContinueGrapple())
            packet.booleanVariables |= (short)(1 << NetworkPlayerVariables.Flags.isDoContinueGrapple.ordinal());
        // State packets start timed actions; movement flags must preserve them until exit.
        if (human.player.isPerformingAnAction() || human.companionReloadPresentation)
            packet.booleanVariables |= (short)(1 << NetworkPlayerVariables.Flags.isPerformingAction.ordinal());
        packet.disconnected = false;
        var animation = motion.animation();
        boolean fast = motion.gait() == Gait.RUN || motion.gait() == Gait.SPRINT;
        human.movementVariables.set(packet.variables, animation.walkInjury(),
            fast ? animation.runSpeed() : animation.walkSpeed());
        return packet;
    }

    private static void movementPresentation(ServerHuman human, UdpConnection connection, ServerHumanMovement.Snapshot motion, long now) {
        var previous = human.movementPresentation.get(connection);
        boolean running = motion.gait() == Gait.RUN;
        boolean sprinting = motion.gait() == Gait.SPRINT;
        boolean changed = previous == null || running != previous.running() || sprinting != previous.sprinting();
        boolean retry = !changed && previous.retryAt() != 0 && now - previous.retryAt() >= 0;
        boolean injuryChanged = previous == null || !motion.animation().equals(previous.animation());
        if (!changed && !retry && !injuryChanged) return;
        if (changed || retry) {
            new ServerHumanGaitPacket(human.player, motion.gait()).sendToClient(PacketTypes.PacketType.State, connection);
        }
        if (injuryChanged || retry) {
            INetworkPacket.send(connection, PacketTypes.PacketType.PlayerInjuries, human.player);
        }
        // A newly announced actor may still be queued for addition to the
        // observer's cell, where vanilla ignores State until it joins the list.
        long retryAt = changed ? now + STATE_RETRY_NANOS : retry ? 0 : previous.retryAt();
        human.movementPresentation.put(connection, new MovementPresentation(running, sprinting, motion.animation(), retryAt));
    }

    static void remove(ServerHuman human, UdpConnection connection) {
        INetworkPacket.send(connection, PacketTypes.PacketType.PlayerTimeout, human.player);
    }

    static void emote(ServerHuman human, UdpConnection connection, boolean playing) {
        new ServerHumanEmotePacket(human, playing).sendToClient(PacketTypes.PacketType.State, connection);
    }

    static void reload(ServerHuman human, boolean playing) {
        human.requireAuthority();
        if (human.companionReloadPresentation == playing) return;
        human.companionReloadPresentation = playing;
        for (var viewer : human.viewers) {
            if (human.isRelevant(viewer)) sendReload(human, viewer, playing);
        }
    }

    private static void sendReload(ServerHuman human, UdpConnection connection, boolean playing) {
        try {
            new ServerHumanReloadPacket(human, playing).sendToClient(PacketTypes.PacketType.State, connection);
        } catch (RuntimeException | LinkageError failure) {
            HumanLog.log(HumanLog.Level.ERROR, () -> "NPC reload presentation failed key="
                    + human.definition.key() + " issue=" + failure.getClass().getSimpleName());
        }
    }

    static void equipment(ServerHuman human){for(var viewer:human.viewers)if(human.isRelevant(viewer))equipment(human,viewer);}
    private static void equipment(ServerHuman human,UdpConnection connection){
        var primary=human.player.getPrimaryHandItem();var secondary=human.player.getSecondaryHandItem();
        var weapon=primary instanceof zombie.inventory.types.HandWeapon w?w:null;
        var snapshot=new Equipment(primary==null?-1:primary.getID(),secondary==null?-1:secondary.getID(),
            primary==null?0:primary.getCondition(),primary==null?0:primary.getCurrentAmmoCount(),
            weapon!=null&&weapon.isRoundChambered(),weapon!=null&&weapon.isJammed(),
            weapon!=null&&weapon.isContainsClip());
        var previous=human.equipmentPresentation.get(connection);
        if(snapshot.equals(previous)||primary==null&&previous==null)return;
        INetworkPacket.send(connection,PacketTypes.PacketType.Equip,human.player);
        human.equipmentPresentation.put(connection,snapshot);
    }
    static void aim(ServerHuman human,boolean enabled){
        if(human.aiming==enabled)return;
        human.aiming=enabled;human.player.setIsAiming(enabled);
        for(var viewer:human.viewers)if(human.isRelevant(viewer))new ServerHumanAimPacket(human,enabled).sendToClient(PacketTypes.PacketType.State,viewer);
    }

    static void hey(ServerHuman human){
        // Stock transmitPlayerVoiceSound only transmits from a client. Server-owned actors send directly.
        for(var viewer:human.viewers)if(human.isRelevant(viewer))
            zombie.network.packets.INetworkPacket.send(viewer,PacketTypes.PacketType.PlaySound,"ShoutHey",(byte)2,human.player);
        human.player.addWorldSoundUnlessInvisible(30,30,false);
    }

    static boolean shout(ServerHuman human,String text){
        float range=NpcChat.range();if(range<=0)return false;
        boolean sent=false;
        for(var viewer:human.viewers){
            if(!human.isRelevant(viewer))continue;
            for(int slot=0;slot<4;slot++){
                var listener=viewer.getPlayerAt(slot);
                if(listener==null||listener.isDead()||listener.getZi()!=human.player.getZi())continue;
                double dx=listener.getX()-human.player.getX(),dy=listener.getY()-human.player.getY();
                if(dx*dx+dy*dy>range*range)continue;
                sent|=NpcChat.send(listener.getOnlineID(),human.player.getUsername(),text,true);break;
            }
        }
        return sent;
    }

    static boolean say(ServerHuman human, String text) {
        boolean sent = false;
        for (UdpConnection connection : human.viewers) {
            if (!human.isRelevant(connection)) continue;
            // One chat packet per connection, including split-screen viewers.
            for (int slot = 0; slot < 4; slot++) {
                IsoPlayer listener = connection.getPlayerAt(slot);
                if (listener == null || listener.isDead() || listener.getZi() != human.player.getZi()) continue;
                double dx = listener.getX() - human.player.getX();
                double dy = listener.getY() - human.player.getY();
                if (dx * dx + dy * dy > 30.0 * 30.0) continue;
                sent |= NpcChat.send(listener.getOnlineID(), human.player.getUsername(), text,false);
                break;
            }
        }
        return sent;
    }
}
