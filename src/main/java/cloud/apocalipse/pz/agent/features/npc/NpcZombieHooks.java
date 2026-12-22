package cloud.apocalipse.pz.agent.features.npc;

import java.util.*;
import cloud.apocalipse.pz.agent.features.npcbridge.CompanionZombies;
import cloud.apocalipse.pz.agent.features.npc.zombies.*;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.MovingObjectUpdateSchedulerUpdateBucket;
import zombie.UpdateSchedulerSimulationLevel;
import zombie.core.raknet.UdpConnection;
import zombie.popman.NetworkZombieManager;
import zombie.network.GameServer;
import zombie.network.packets.character.*;
import zombie.core.skinnedmodel.advancedanimation.AnimEvent;
import zombie.core.skinnedmodel.advancedanimation.AnimEventSetVariable;
import zombie.core.skinnedmodel.advancedanimation.AnimationVariableReference;
import zombie.core.skinnedmodel.advancedanimation.AnimationVariableSource;

/** Preserves native ownership lists and packet bookkeeping; adds only NPC authority/overlay. */
public final class NpcZombieHooks {
    private static List<IsoZombie> relays=List.of();
    public static boolean auth(Object object){
        if(!ServerHumanFactory.ready())return false;
        var zombie=(IsoZombie)object;
        if (CompanionZombies.owns(zombie)) return true;
        if(ServerCorpseDragAuthority.controls(zombie)){
            if(zombie.getOwner()!=null)NetworkZombieManager.getInstance().moveZombie(zombie,null,null);
            return true;
        }
        return ServerZombieController.getInstance().retainOrAcquire(zombie);
    }
    public static boolean companionSimulation(Object character, String phase) {
        var body = (IsoZombie)character;
        if (!CompanionZombies.owns(body)) return false;
        if (phase.equals("update") && !body.indoorZombie && body.legsSprite != null) {
            // Keep the dedicated server's Lua observation while the companion integrates movement.
            zombie.Lua.LuaEventManager.triggerEvent("OnZombieUpdate", body);
        }
        return true;
    }
    public static boolean move(Object object,Object owner){
        if (!ServerHumanFactory.ready() || owner == null) return false;
        var zombie = (IsoZombie)object;
        if (controlled(zombie)) return true;
        // An explicit native client transfer supersedes a companion grant. Remove
        // its token before vanilla changes the connection owner.
        CompanionZombies.revokeForTransfer(zombie, "vanilla_owner");
        return false;
    }
    public static Object ownerBeforeMove(Object character) {
        return GameServer.server && ServerHumanFactory.ready() ? ((IsoZombie) character).getOwner() : null;
    }
    public static void ownershipChanged(Object character, Object previousOwner) {
        var zombie = (IsoZombie) character;
        var previous = (UdpConnection) previousOwner;
        if (!GameServer.server || !ServerHumanFactory.ready() || previous == zombie.getOwner()) return;
        if (zombie.getOwner() != null) CompanionZombies.revokeForTransfer(zombie, "vanilla_owner_changed");
        ServerZombieController.getInstance().ownerChanged(zombie);
        if (previous != null && (awaitingOwnerUpdate(zombie) || zombie.getOwner() == null && controlled(zombie))) {
            if (ZombieAuthorityPackets.revoke(previous)) {
                ZombieHandoffTrace.server(zombie, "revocation_submitted");
            }
        }
    }
    public static boolean awaitingOwnerUpdate(IsoZombie zombie) {
        return ServerHumanFactory.ready() && ServerZombieController.getInstance().relayingHandoff(zombie);
    }
    private static boolean controlled(IsoZombie z){return ServerZombieController.getInstance().controls(z)||ServerCorpseDragAuthority.controls(z);}
    public static void beginFrame(){
        relays=List.of();if(ServerHumanFactory.ready())ServerZombieController.getInstance().beginFrame();
    }
    public static void endFrame(){
        if(!ServerHumanFactory.ready())return;
        var result=new LinkedHashSet<IsoZombie>();
        ServerZombieController.getInstance().addRelays(result);
        ServerCorpseDragAuthority.addRelays(result);
        CompanionZombies.relays().forEach(zombie -> { if (CompanionZombies.owns(zombie)) result.add(zombie); });
        relays = List.copyOf(result);
    }
    /** Immutable candidates for the current owner-thread packer frame. */
    public static List<IsoZombie> serverRelays() { return relays; }

    public static boolean ownsServerRelay(IsoZombie zombie) {
        return ServerHumanFactory.ready() && (CompanionZombies.owns(zombie) || controlled(zombie)
            || ServerZombieController.getInstance().relayingHandoff(zombie));
    }

    public static void received(Object character){
        if (!ServerHumanFactory.ready()) return;
        var zombie = (IsoZombie) character;
        ServerZombieController.getInstance().received(zombie, zombie.zombiePacket);
    }
    public static void beforeOwnerApply(Object character, Object update) {
        if (!GameServer.server || !ServerHumanFactory.ready()) return;
        var zombie = (IsoZombie) character;
        var packet = (ZombiePacket) update;
        ServerZombieController.getInstance().protectHandoffHealth(zombie, packet);
        if (packet.target == -1 || !HumanLog.enabled(HumanLog.Level.DEBUG)) return;
        if (zombie.target instanceof IsoPlayer player && player.getOnlineID() == packet.target
            && zombie.realState == packet.realState) return;
        var human = ServerHumanFactory.activeZombieVictim(packet.target);
        if (human != null) {
            HumanLog.log(HumanLog.Level.DEBUG, () -> "npc combat authority phase=client_reported_target; key="
                + human.definition.key() + "; playerId=" + packet.target + "; zombieId=" + zombie.onlineId
                + "; state=" + packet.realState + "; npcHealth=" + human.player.getHealth()
                + "; npcDead=" + human.player.isDead() + "; godMode=" + human.profile.cheats().godMode());
        }
    }
    public static Object resolveOwnerReportedTarget(Map<?, ?> players, Object id) {
        Object player = players.get(id);
        if (player != null || !ServerHumanFactory.ready()) return player;
        var human = ServerHumanFactory.activeZombieVictim((Short) id);
        return human == null || human.player.isDead() || human.state.snapshot().dead() ? null : human.player;
    }
    public static void prepare(Object packet,Object object){
        if(!ServerHumanFactory.ready())return;
        var zombie=(IsoZombie)object;
        ServerZombieController.getInstance().prepare(zombie,(ZombiePacket)packet);ServerCorpseDragAuthority.prepare(zombie,(ZombiePacket)packet);
    }
    public static int append(Object packer,Object viewer,Object outbound){
        if(!ServerHumanFactory.ready())return 0;
        var connection=(UdpConnection)viewer;var packet=(ZombieSynchronizationPacket)outbound;int count=0;
        if(connection==null||!connection.isFullyConnected())return 0;
        var ids=(Map<UdpConnection,List<Short>>)NpcNativeAccess.get(packer,"zombiesToSend");
        for(var z:relays){
            if(packet.sendQueue.size()>=300)break;
            if(!ownsServerRelay(z)||z.onlineId==-1||z.getOwner()==connection&&!awaitingOwnerUpdate(z)||packet.sendQueue.contains(z)
                ||!connection.RelevantTo(z.getX(),z.getY(),(connection.getRelevantRange()-2)*10))continue;
            z.zombiePacket.set(z);prepare(z.zombiePacket,z);packet.sendQueue.add(z);
            ids.computeIfAbsent(connection,k->new ArrayList<>()).add(z.getOnlineID());z.zombiePacketUpdated=false;count++;
        }
        return count;
    }
    public static void hit(Object object){if(ServerHumanFactory.ready()&&object instanceof IsoZombie zombie)ServerZombieController.getInstance().hit(zombie);}
    public static boolean nativeSimulation(Object character) {
        return zombie.network.GameServer.server && character instanceof IsoZombie zombie && ServerHumanFactory.ready()
            && ServerZombieController.getInstance().nativeSimulation(zombie);
    }
    public static boolean blocksAnimationVariables(Object character) {
        return zombie.network.GameServer.server && !nativeSimulation(character);
    }
    public static AnimationVariableSource animationVariables(Object character) {
        return nativeSimulation(character) ? ServerZombieController.getInstance().animationVariables((IsoZombie) character) : null;
    }
    public static void applyNativeAnimationVariableEvent(Object character,Object event) {
        if (!nativeSimulation(character)) return;
        // Dedicated zombies have no constructor-installed variable event listeners.
        var zombie = (IsoZombie) character;
        if (event instanceof AnimEventSetVariable set) {
            set.variableReference.setVariable(zombie,set.setVariableValue);
        } else if (event instanceof AnimEvent clear && "ClearVariable".equalsIgnoreCase(clear.eventName)) {
            AnimationVariableReference.fromRawVariableName(clear.parameterValue).clearVariable(zombie);
        } else if (event instanceof AnimEvent stand && "IsAlmostUp".equalsIgnoreCase(stand.eventName)) {
            ServerZombieController.getInstance().nativeAlmostUp(zombie);
        }
    }
    public static void scheduleNative(Object buckets) {
        if (!zombie.network.GameServer.server || !ServerHumanFactory.ready()) return;
        var full = ((MovingObjectUpdateSchedulerUpdateBucket[]) buckets)[UpdateSchedulerSimulationLevel.FULL.getUpdateOrderIndex()];
        ServerZombieController.getInstance().scheduleNative(full::add);
    }
    public static void beginNativeAttack(Object character) {
        if (nativeSimulation(character)) ServerZombieController.getInstance().beginNativeAttack((IsoZombie) character);
    }
    public static boolean nativeAttackContact(Object character, String reaction) {
        if (!nativeSimulation(character)) return false;
        ServerZombieController.getInstance().nativeAttackContact((IsoZombie) character, reaction);
        return true;
    }
    public static boolean blocksNativeRetarget(Object character,Object target) {
        return target!=null && nativeSimulation(character)
            && !ServerZombieController.getInstance().isEncounterTarget((IsoZombie) character,target);
    }
    public static boolean nativeTargetVisible(Object character) {
        return ServerZombieController.getInstance().nativeTargetVisible((IsoZombie) character);
    }
    public static float visionLight(zombie.iso.IsoGridSquare square, int playerIndex) {
        // Dedicated remote bodies may have no local JNI lighting slot. Vanilla's
        // getLightLevel(-1) constructs JNILighting(-1), whose update indexes four slots.
        // Use the same ambient value as updateVisionRadius's no-player branch.
        if (GameServer.server && (playerIndex < 0 || playerIndex >= IsoPlayer.players.length)) {
            var climate = zombie.iso.weather.ClimateManager.getInstance();
            return Math.min(climate.getDayLightStrength(), climate.getAmbient());
        }
        return square.getLightLevel(playerIndex);
    }
    public static void keepLungeDirection(Object character) {
        if (!(character instanceof IsoZombie z) || z.vectorToTarget.x!=0 || z.vectorToTarget.y!=0
            || !nativeSimulation(z)) return;
        // Native lunge normalizes this vector even when both actors share a position.
        var forward = z.getForwardDirection();
        z.vectorToTarget.set(forward.x*.001f,forward.y*.001f);
    }
    static void reset(){relays=List.of();ServerZombieController.getInstance().reset();ServerCorpseDragAuthority.reset();}
}
