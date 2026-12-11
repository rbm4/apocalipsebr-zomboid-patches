package cloud.apocalipse.pz.agent.features.npc;

import java.util.List;
import cloud.apocalipse.pz.agent.features.npc.zombies.ServerZombieController;
import cloud.apocalipse.pz.agent.features.npc.zombies.ZombieVictimPort;
import zombie.characters.IsoZombie;

/** All NPC vulnerability policy stays with the human owner, independently of zombie transport. */
final class ServerHumanZombieVictims implements ZombieVictimPort {
    public List<Victim> snapshot(){
        return ServerHumanFactory.activeZombieVictims().stream().map(this::snapshot).filter(java.util.Objects::nonNull).toList();
    }
    private Victim snapshot(ServerHuman human){
        return human==null || human.state.snapshot().dead() || human.player.isDead()
            || human.profile.cheats().ghostMode() || human.profile.cheats().invisible() ? null
            : new Victim(human.player.getOnlineID(),human.player,human.player.getX(),human.player.getY(),human.player.getZi());
    }
    public Victim resolve(short id){
        return snapshot(ServerHumanFactory.activeZombieVictim(id));
    }
    public String strike(Victim expected,IsoZombie attacker,String reaction){
        var current=resolve(expected.id());
        if(current==null || current.body()!=expected.body())return "victim_lost";
        var human=ServerHumanFactory.activeZombieVictim(expected.id());
        if(human==null)return "victim_lost";
        if(human.profile.cheats().godMode()){
            traceStrike(human, attacker, reaction, "would_hit_god_mode");
            return "would_hit_god_mode";
        }
        long now=System.nanoTime();
        if(human.biteGuard.matches(attacker.getOnlineID(),attacker.getID(),now)
            &&"FRONT".equals(human.player.testDotSide(attacker))){
            traceStrike(human,attacker,reaction,"frontal_attack_defended");
            return "frontal_attack_defended";
        }
        var body=human.player.getBodyDamage();
        if(body==null)return "body_unavailable";
        human.player.setAttackedBy(attacker);
        body.calculateOverallHealth();
        float before=body.getOverallBodyHealth();
        float legBefore=ServerHumanPhysiology.nativeLegInjury(human.player);
        boolean hit=body.AddRandomDamageFromZombie(attacker,reaction,-1);
        body.calculateOverallHealth();
        float loss=Math.clamp((before-body.getOverallBodyHealth())/100F,0,1);
        if(loss>0&&human.healing!=null)human.healing.hurt(now);
        human.physiology.importNativeDamage(loss,legBefore);
        if(!human.player.isDeathDragDown()&&ServerZombieController.getInstance().legacyDragDown(current,attacker)){
            human.player.setHitReaction("EndDeath");
            human.player.setDeathDragDown(true);
        }
        boolean dragDown=human.player.isDeathDragDown();
        if(dragDown)human.state.dispatch(new cloud.apocalipse.pz.agent.features.npc.state.HumanMutation.Kill());
        human.physiology.project();
        String appliedReaction=human.player.getHitReaction();
        if(appliedReaction!=null&&!appliedReaction.isEmpty()&&!human.state.snapshot().dead())
            human.biteReaction.begin(appliedReaction,now);
        boolean damageCommitted=hit||dragDown;
        if(damageCommitted){
            String presentation=appliedReaction==null||appliedReaction.isEmpty()?"Bite":appliedReaction;
            attacker.setAttackDidDamage(true);
            ServerHumanTransport.bite(human,attacker,presentation);
        }
        if(loss>0)human.speech.damage(null,loss,null,now);
        String outcome = damageCommitted ? "native_damage=" + loss : "defended";
        traceStrike(human, attacker, reaction, outcome);
        return outcome;
    }

    private static void traceStrike(ServerHuman human, IsoZombie attacker, String reaction, String outcome) {
        HumanLog.log(HumanLog.Level.DEBUG, () -> "npc combat authority phase=server_strike; key="
            + human.definition.key() + "; playerId=" + human.player.getOnlineID() + "; zombieId=" + attacker.getOnlineID()
            + "; reaction=" + reaction + "; outcome=" + outcome + "; npcHealth=" + human.player.getHealth()
            + "; npcDead=" + human.player.isDead() + "; dragDown=" + human.player.isDeathDragDown()
            + "; authoritativeDead=" + human.state.snapshot().dead());
    }
}
