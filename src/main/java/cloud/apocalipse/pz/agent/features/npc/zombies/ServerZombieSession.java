package cloud.apocalipse.pz.agent.features.npc.zombies;

import cloud.apocalipse.pz.agent.features.npc.zombies.ZombieVictimPort.Victim;
import zombie.GameTime;
import zombie.ai.states.AttackState;
import zombie.ai.states.LungeState;
import zombie.core.skinnedmodel.advancedanimation.AnimationVariableSource;

/** One incarnation and one target. Timers never replay attacks after a stalled server tick. */
final class ServerZombieSession {
    enum Phase { PURSUIT, WINDUP, RECOVERY }
    static final long STRIKE_GRACE_NANOS=750_000_000L;
    static final double LOCAL_PURSUIT_RANGE=24;
    final ServerZombieNativeAdapter nativeBody;
    final Victim identity;
    final boolean nativeSimulation;
    final AnimationVariableSource animationVariables;
    boolean engaged;
    Phase phase = Phase.PURSUIT;
    long lastUpdate, phaseUntil, nextRoute;
    long lastSeen, progressAt;
    float progressX, progressY;
    boolean committed;
    boolean routeReady;
    String result = "pursuit";
    private long nextNativeRelay;
    private String lastNativeState;
    private boolean reactingToHit;
    private long hitTransitionUntil;
    private String retainedNativeState;
    private boolean distantApproach;

    ServerZombieSession(ServerZombieNativeAdapter nativeBody, Victim target, long now,boolean engaged,boolean nativeSimulation,boolean ownerPursuit) {
        this.nativeBody = nativeBody; identity = target;
        this.nativeSimulation=nativeSimulation;
        animationVariables=nativeSimulation?new AnimationVariableSource():null;
        this.engaged=engaged;
        distantApproach=ownerPursuit&&nativeBody.distance(target)>LOCAL_PURSUIT_RANGE;
        lastUpdate = lastSeen = progressAt = now;
        progressX = nativeBody.x(); progressY = nativeBody.y();
    }

    String update(Victim victim, ZombieVictimPort victims, long now) {
        float seconds = (float)Math.clamp((now-lastUpdate)/1_000_000_000.0, 0, .15);
        lastUpdate = now;
        if (victim == null || victim.body() != identity.body()) return "victim_lost";
        if (!nativeBody.valid()) return "body_removed_or_dead";
        if (nativeBody.needsNativeTraversal()) return "native_stairs";
        double distance=nativeBody.distance(victim);
        if (nativeBody.z()!=victim.z() || distance>LOCAL_PURSUIT_RANGE&&!distantApproach) return "out_of_scope";
        if (distantApproach && distance<=LOCAL_PURSUIT_RANGE) {
            distantApproach=false;
            lastSeen=now;
        }
        if (nativeSimulation && nativeBody.weaponReaction()) {
            pauseForReaction(now);
            return null;
        }
        String nativeState = nativeSimulation ? nativeBody.continueEncounterState(victim) : null;
        if (nativeState != null) {
            if (!nativeState.equals(retainedNativeState)) {
                nativeBody.diagnostic("native_state_retained", nativeState + "; target=" + identity.id());
            }
            retainedNativeState = nativeState;
            committed = true;
            lastSeen = now;
            resetProgress(now);
            return null;
        }
        if (retainedNativeState != null) {
            nativeBody.diagnostic("native_state_resumed", retainedNativeState + "; target=" + identity.id());
            retainedNativeState = null;
            nextRoute = now;
        }
        if (nativeBody.interrupted(nativeSimulation)) return "native_reaction";
        if (!engaged && nativeBody.playerTakesPriority(victim)) return "player_priority";
        if (reactingToHit) {
            if (now < hitTransitionUntil) return null;
            reactingToHit = false;
            nextRoute = now;
            nativeBody.diagnostic("hit_reaction_resumed", "target=" + identity.id());
        }
        boolean visible = !distantApproach&&nativeBody.visible(victim);
        if (visible || distance<6 && (routeReady || nativeSimulation)) lastSeen = now;
        if (!distantApproach && now-lastSeen > 5_000_000_000L) return "target_memory_expired";
        nativeBody.target(victim);
        if (nativeSimulation) return updateNative(victim, visible, now);

        if (phase == Phase.RECOVERY) {
            resetProgress(now);
            nativeBody.present(false, false);
            if (now >= phaseUntil) phase = Phase.PURSUIT;
            return null;
        }
        if (phase == Phase.WINDUP) {
            resetProgress(now);
            nativeBody.present(false, true);
            // A late tick must not turn a long-finished animation into a delayed bite.
            if (!committed && now >= phaseUntil) {
                committed = true;
                result = now-phaseUntil > STRIKE_GRACE_NANOS ? "strike_expired"
                    : nativeBody.contact(victim,.72) ? victims.strike(victim, nativeBody.zombie,"Bite") : "contact_lost";
                nativeBody.diagnostic("strike", result);
                phase = Phase.RECOVERY;
                phaseUntil = now + 900_000_000L;
                nativeBody.present(false, false);
            }
            return null;
        }
        if (nativeBody.contact(victim,.72)) {
            phase = Phase.WINDUP; committed = false;
            phaseUntil = now + 550_000_000L;
            nativeBody.present(false, true);
            nativeBody.diagnostic("windup", "contact");
            return null;
        }
        if (now >= nextRoute) {
            nextRoute = now + 750_000_000L;
            routeReady=nativeBody.route(victim);
        }
        if(!routeReady){
            nativeBody.present(false, false);
            return now-progressAt >= 10_000_000_000L ? "route_unavailable" : null;
        }
        boolean moved = nativeBody.move(victim, seconds);
        if(nativeBody.needsNativeTraversal())return "native_stairs";
        nativeBody.present(moved, false);
        float dx=nativeBody.x()-progressX, dy=nativeBody.y()-progressY;
        if (dx*dx+dy*dy >= .04F) {
            progressX=nativeBody.x(); progressY=nativeBody.y(); progressAt=now;
        }
        if (now-progressAt >= 10_000_000_000L) return "pursuit_stalled";
        return null;
    }

    void weaponHit(long now) {
        // The hit hook runs before the animator enters its reaction state.
        hitTransitionUntil = now + 250_000_000L;
        pauseForReaction(now);
    }

    private void pauseForReaction(long now) {
        if (!reactingToHit) {
            reactingToHit = true;
            nativeBody.diagnostic("hit_reaction_retained", "target=" + identity.id());
        }
        committed = true;
        lastSeen = now;
        resetProgress(now);
    }
    private String updateNative(Victim victim,boolean visible,long now) {
        var zombie = nativeBody.zombie;
        // Detached NPCs do not run vanilla's player spotting loop.
        zombie.setTargetSeenTime(visible ? zombie.getTargetSeenTime()+GameTime.getInstance().getRealworldSecondsSinceLastUpdate() : 0);
        victim.body().setCurrentSquare(victim.body().getCell().getGridSquare(victim.body().getXi(),victim.body().getYi(),victim.z()));
        zombie.vectorToTarget.set(victim.x()-nativeBody.x(), victim.y()-nativeBody.y());
        var state = zombie.getCurrentState();
        if (now >= nextRoute && state != AttackState.instance() && state != LungeState.instance()) {
            zombie.allowRepathDelay=0;
            zombie.pathToCharacter(victim.body());
            nextRoute=now+750_000_000L;
        }
        if (!distantApproach && state == AttackState.instance() || Math.hypot(nativeBody.x()-progressX,nativeBody.y()-progressY)>=.2) {
            resetProgress(now);
        }
        return now-progressAt>=10_000_000_000L?"pursuit_stalled":null;
    }
    void nativeContact(Victim victim,ZombieVictimPort victims,String reaction) {
        if(committed || reactingToHit)return;
        committed=true;
        var zombie=nativeBody.zombie;
        String outcome=victim!=null && victim.body()==identity.body() && zombie.getTarget()==victim.body()
            && nativeBody.contact(victim,1.0) ? victims.strike(victim,zombie,reaction) : "contact_lost";
        zombie.setVariable("AttackDidDamage",outcome.startsWith("native_damage="));
        nativeBody.diagnostic("native_strike",outcome);
    }
    boolean relayDue(long now) {
        if (!nativeSimulation) return nativeBody.relayDue(now);
        String state=nativeBody.zombie.getAdvancedAnimator().getCurrentStateName();
        if(now<nextNativeRelay && java.util.Objects.equals(state,lastNativeState))return false;
        lastNativeState=state;
        nextNativeRelay=now+200_000_000L;
        return true;
    }
    private void resetProgress(long now) {
        progressAt=now;progressX=nativeBody.x();progressY=nativeBody.y();
    }
}
