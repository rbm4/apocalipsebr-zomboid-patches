package cloud.apocalipse.pz.agent.features.npc;

import java.util.*;
import zombie.AttackType;
import zombie.CombatManager;
import zombie.characters.CharacterStat;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.core.random.Rand;
import zombie.inventory.types.HandWeapon;
import zombie.network.PacketTypes;
import zombie.network.fields.hit.HitInfo;
import zombie.network.fields.hit.Hit;
import zombie.network.packets.hit.PlayerHit;
import zombie.network.packets.INetworkPacket;
import cloud.apocalipse.pz.agent.features.npc.state.*;

/** Native packet construction and local native processing, never a fake client receive/ownership path. */
final class ServerHumanCombatNetwork {
    private ServerHumanCombatNetwork() { }
    static boolean clearBodies(ServerHuman human,IsoGameCharacter target){return clearBodies(human,target,human.player.getX(),human.player.getY());}
    static boolean clearBodies(ServerHuman human,IsoGameCharacter target,float fromX,float fromY){
        double dx=target.getX()-fromX,dy=target.getY()-fromY,length=dx*dx+dy*dy;
        if(length<.0001)return true;
        int steps=(int)Math.ceil(Math.sqrt(length)*2);if(steps>64)return false;
        int inspected=0;var seen=Collections.newSetFromMap(new IdentityHashMap<Object,Boolean>());
        for(int n=0;n<=steps;n++){
            var square=human.player.getCell().getGridSquare((int)Math.floor(fromX+dx*n/steps),(int)Math.floor(fromY+dy*n/steps),human.player.getZi());
            if(square==null)return false;
            for(var object:square.getMovingObjects()){
                if(++inspected>256)return false;
                if(!(object instanceof IsoGameCharacter body)||body==target||body==human.player||!seen.add(body))continue;
                if(body.isDead()||body.getHealth()<=0)continue;
                double t=((body.getX()-fromX)*dx+(body.getY()-fromY)*dy)/length;
                if(t<=0||t>=1)continue;
                double ox=body.getX()-(fromX+t*dx),oy=body.getY()-(fromY+t*dy);
                if(ox*ox+oy*oy<.35*.35)return false;
            }
        }
        return true;
    }
    static boolean commit(ServerHuman human,IsoGameCharacter target,int itemId,long execution,long strike,long now){
        if(human.state.snapshot().dead()||human.player.isDead())return false;
        HandWeapon weapon=human.inventory.item(itemId);
        if(weapon==null||human.player.getPrimaryHandItem()!=weapon||weapon.getCondition()<=0||target.isDead()||human.movement.traversing())return false;
        if(target instanceof zombie.characters.IsoPlayer player&&(!ServerHumanRetaliation.pvp(human.player,player,weapon.isRanged())
            ||!human.perception.eligible(player)||!human.perception.visible(player)
            ||!human.territory.contains(player.getX(),player.getY(),player.getZ())
            ||!human.territory.contains(human.player.getX(),human.player.getY(),human.player.getZ())))return false;
        var actor=human.player;
        if(!ServerHumanAttackLine.clear(human,target,actor.getX(),actor.getY(),weapon.isRanged()))return false;
        if(human.healing!=null)human.healing.combat(now);
        actor.setUseHandWeapon(weapon);
        boolean floor=target.isOnFloor();
        short targetId=target.getOnlineID();
        int targetInstance=target.getID();
        human.biteGuard.clear();
        AttackOutcome outcome=resolveOwnedAttack(human,weapon,target,floor,execution,strike,now,
            rangedWeapon -> Rand.Next(10_000)<Math.round(human.profile.combat().hitChance(rangedWeapon.getHitChance())*100));
        if(outcome==AttackOutcome.HIT&&!floor&&target instanceof IsoZombie)
            human.biteGuard.hit(targetId,targetInstance,now+human.profile.combat().attackFollowThroughNanos());
        return true;
    }

    enum AttackOutcome { HIT, MISS }

    @FunctionalInterface
    interface RangedHitPolicy {
        boolean hits(HandWeapon weapon);
    }

    /**
     * Owner-thread resolution and native presentation for an already validated attack.
     * The caller owns weapon selection, use-weapon setup, target eligibility, and
     * bite guard bookkeeping. The target must be a zombie or player. This is not
     * a network entry point. The policy is called once for ranged attacks and
     * never for melee. A miss still performs native attack presentation.
     * Failures propagate after scoped presentation cleanup, without rolling back
     * native effects already applied.
     */
    static AttackOutcome resolveOwnedAttack(ServerHuman human,HandWeapon weapon,IsoGameCharacter target,
                                            boolean floor,long execution,long strike,long now,RangedHitPolicy rangedHitPolicy) {
        var actor=human.player;
        try (var attack = new AttackPresentation(actor,weapon.isRanged(),floor)) {
            return applyAttack(human,target,execution,strike,now,weapon,actor,rangedHitPolicy,false);
        }
    }

    static void resolveOwnedShove(ServerHuman human, IsoZombie target, long execution, long now) {
        var actor = human.player;
        try (var attack = new AttackPresentation(actor, false, false)) {
            actor.setDoShove(true);
            actor.setAttackType(AttackType.SHOVE);
            applyAttack(human, target, execution, 1, now, actor.bareHands, actor, ignored -> false, true);
        }
    }

    private static AttackOutcome applyAttack(ServerHuman human,IsoGameCharacter target,long execution,long strike,long now,
                                             HandWeapon weapon,IsoPlayer actor,RangedHitPolicy rangedHitPolicy,boolean shove) {
        actor.useChargeDelta=2;
        var vars=actor.getAttackVars();vars.clear();vars.setWeapon(weapon);vars.aimAtFloor=target.isOnFloor();vars.useChargeDelta=2;vars.doShove=shove;
        vars.targetDistance=(float)Math.hypot(actor.getX()-target.getX(),actor.getY()-target.getY());
        if(target.isOnFloor())vars.targetOnGround.set(target);else vars.targetStanding.set(target);
        actor.getHitInfoList().clear();
        actor.getHitInfoList().add(new HitInfo().init(target,1,vars.targetDistance*vars.targetDistance,target.getX(),target.getY(),target.getZ()));
        boolean hit=!weapon.isRanged()||rangedHitPolicy.hits(weapon);
        // Native ranged calculateCritChance reads client lighting using playerIndex.
        // Detached server actors have index -1: use the authored firearm chance instead.
        int criticalChance=shove?0:weapon.isRanged()?Math.round(weapon.getCriticalChance()):actor.calculateCritChance(target);
        boolean critical=hit&&Rand.Next(100)<Math.clamp(criticalChance,0,100);
        actor.setCriticalHit(critical);
        float before=target.getHealth();
        short targetId=target.getOnlineID();
        float committed=0;
        var hits=new ArrayList<Hit>();
        if(hit){
            actor.setVariable("ZombieHitReaction",weapon.isRanged()&&target instanceof IsoZombie?"Shot":"HeadLeft");
            // "Shot" is the attacker's unresolved marker, not a playable victim
            // clip. Vanilla CombatManager.processHit resolves it before packing.
            // Use a concrete non-fall reaction here without rerolling criticals
            // through the client-only lighting/ballistics path on this NPC.
            target.setHitReaction(weapon.isRanged()?(target.isOnFloor()?"Floor":"ShotChestL"):"HeadLeft");
            float rolled=shove?0:Rand.Next(weapon.getMinDamage(),weapon.getMaxDamage());
            if(!weapon.isRanged())rolled*=weapon.getDamageMod(actor)*actor.getHittingMod();
            // Let native code resolve hit force/modifiers first; calibration must not inflate knockback.
            float resolved=target.processHitDamage(weapon,actor,rolled,shove,1);
            float damage=shove?0:target instanceof IsoZombie?cloud.apocalipse.pz.agent.features.npc.brain.HumanCombatDamage.packetDamage(resolved,weapon.isRanged()):Math.clamp(resolved,0,100);
            committed=damage;
            double dx=target.getX()-actor.getX(),dy=target.getY()-actor.getY(),distance=Math.max(.001,Math.hypot(dx,dy));
            hits.add(new ServerHumanCommittedHit(damage,target.getHitForce(),(float)(dx/distance),(float)(dy/distance),shove));
        }
        actor.setAttackTargetSquare(target.getCurrentSquare());
        PlayerHit packet=hit?(target instanceof IsoZombie z?new ServerHumanHitPacket(actor,weapon,z,hits):new ServerHumanPlayerHitPacket(actor,weapon,(zombie.characters.IsoPlayer)target,hits)):new ServerHumanMissPacket(actor,weapon);
        var packetType=hit?(target instanceof IsoZombie?PacketTypes.PacketType.PlayerHitZombie:PacketTypes.PacketType.PlayerHitPlayer):PacketTypes.PacketType.PlayerHitSquare;
        ServerHumanTransport.equipment(human);
        // Native client attack presentation is driven by this event, independently of the 500ms movement heartbeat.
        float endurance=actor.getStats().get(CharacterStat.ENDURANCE);
        CombatManager.getInstance().processWeaponEndurance(actor,weapon);
        // If native processing creates a corpse immediately, observers still need the hit first.
        try (var death = packet instanceof ServerHumanHitPacket ? new ServerHumanCombatDeath(targetId) : null) {
            PlayerHit.resetAttackState();
            packet.processClient(null);
            if(packet instanceof ServerHumanHitPacket zombiePacket)zombiePacket.refreshTarget();
            if(packet instanceof ServerHumanPlayerHitPacket playerPacket)playerPacket.target.set((zombie.characters.IsoPlayer)target);
            var envelope=new ServerHumanCombatEnvelope(actor,weapon,packetType,packet);
            for(var viewer:human.viewers)if(human.isRelevant(viewer))envelope.sendToClient(PacketTypes.PacketType.PlayerHit,viewer);
        }
        if(hit)ServerHumanCombatAudio.impact(human,target,weapon);
        float delta=actor.getStats().get(CharacterStat.ENDURANCE)-endurance;
        if(Float.isFinite(delta)&&delta<0)human.state.dispatch(new HumanMutation.Adjust(HumanState.Stat.ENDURANCE,delta));
        actor.getStats().set(CharacterStat.ENDURANCE,human.state.snapshot().vitals().endurance());
        ServerHumanTransport.equipment(human);
        if(weapon.isRanged()){
            actor.addWorldSoundUnlessInvisible(Math.max(1,weapon.getSoundRadius()),Math.max(1,weapon.getSoundVolume()),false);
            for(var viewer:human.viewers)if(human.isRelevant(viewer))
                INetworkPacket.send(viewer,PacketTypes.PacketType.RangedWeaponSound,weapon.getSwingSound(),actor.getX(),actor.getY(),actor.getZ(),actor.getOnlineID(),0F,0F);
        }
        float after=target.getHealth(),packetDamage=committed;
        if(target instanceof zombie.characters.IsoPlayer player)human.speech.attack(player,weapon,now);
        else if(before>0&&target.isDead())human.speech.zombieKilled(now);
        HumanLog.log(HumanLog.Level.DEBUG,()->"combat commit key="+human.definition.key()+"; execution="+execution+"; strike="+strike+"; weapon="+weapon.getFullType()
            +"; target="+targetId+"; hit="+hit+"; critical="+critical+"; packetDamage="+packetDamage+"; health="+before+" -> "+after);
        return hit?AttackOutcome.HIT:AttackOutcome.MISS;
    }

    /** A detached actor never enters SwipeStatePlayer, whose exit normally clears the attack. */
    static final class AttackPresentation implements AutoCloseable {
        private final IsoPlayer actor;

        AttackPresentation(IsoPlayer actor,boolean ranged,boolean floor) {
            this.actor=actor;
            actor.setDoShove(false);
            actor.setAimAtFloor(floor);
            actor.setAttackType(ranged?AttackType.SHOT:floor?AttackType.MELEE_TO_FLOOR:AttackType.MELEE_SWING);
        }

        @Override public void close() {
            actor.setAttackType(AttackType.NONE);
            actor.setDoShove(false);
            actor.setAimAtFloor(false);
            actor.clearVariable("ZombieHitReaction");
        }
    }
}
