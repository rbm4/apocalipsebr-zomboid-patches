package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.state.*;
import zombie.characters.CharacterStat;

/** Simulation-thread adapter. Native body observations are commands; native stats are projections. */
final class ServerHumanPhysiology {
    private final ServerHuman human;
    private float projectedHealth;
    private float observedNativeLegInjury;
    private long lastTick=Long.MIN_VALUE;
    ServerHumanPhysiology(ServerHuman human){this.human=human;project();}

    // Read vanilla's signed aggregate on the owner after native damage commits.
    // The logical injury and its existing treatment lifecycle remain authoritative.
    static float nativeLegInjury(zombie.characters.IsoPlayer player) {
        try {
            float injury = (float) NativeInjury.READ.invokeExact((zombie.characters.IsoGameCharacter) player);
            return Float.isFinite(injury) ? injury : 0;
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Could not read native leg injury", failure);
        }
    }

    /** Only fresh native injury can enter the logical treatment lifecycle. */
    void importNativeDamage(float loss, float previousLegInjury) {
        observedNativeLegInjury = nativeLegInjury(human.player);
        boolean newLegInjury = Math.abs(observedNativeLegInjury) > Math.abs(previousLegInjury)
            || observedNativeLegInjury * previousLegInjury < 0;
        if (loss > 0 || newLegInjury) {
            float leg = newLegInjury ? Math.clamp(observedNativeLegInjury, -1, 1) : 0;
            human.state.dispatch(new HumanMutation.Damage(loss,leg,0,0));
        }
    }

    private static final class NativeInjury {
        static final java.lang.invoke.MethodHandle READ = resolve();

        private static java.lang.invoke.MethodHandle resolve() {
            var character = zombie.characters.IsoGameCharacter.class;
            try {
                return java.lang.invoke.MethodHandles.privateLookupIn(character, java.lang.invoke.MethodHandles.lookup())
                    .findVirtual(character, "getFootInjurySpeedModifier", java.lang.invoke.MethodType.methodType(float.class));
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Missing native leg injury accessor", failure);
            }
        }
    }

    void update(long now){
        float nativeHealth=human.player.getHealth();
        if(human.player.getBodyDamage()!=null)nativeHealth=Math.min(nativeHealth,human.player.getBodyDamage().getOverallBodyHealth()/100F);
        // Import new native loss once. Native regeneration/god-mode resets cannot silently revive/heal logical state.
        if(Float.isFinite(nativeHealth)&&nativeHealth<projectedHealth-0.000001F){
            if(human.healing!=null)human.healing.hurt(now);
            float loss=Math.clamp(projectedHealth-nativeHealth,0,1);
            importNativeDamage(loss,observedNativeLegInjury);
            human.speech.damage(null,loss,null,now);
        }
        float seconds=lastTick==Long.MIN_VALUE?0:(float)Math.max(0,Math.min(.15,(now-lastTick)/1_000_000_000.0));
        lastTick=Math.max(lastTick,now);
        float enduranceRate=switch(human.movement.snapshot().gait()){
            case WALK -> -.25F/140;case RUN -> -.4F/140;case SPRINT -> -1F/140;case IDLE -> 9F/140;
        };
        // Hunger/thirst/fatigue are tracked but autonomous metabolism is not enabled by invented rates.
        human.state.dispatch(new HumanMutation.Advance(seconds,enduranceRate,0,0,0));
        project();
    }
    void project(){
        if (human.playerAccount) return;
        var v=human.state.snapshot().vitals();
        projectedHealth=v.health();
        human.player.setHealth(v.health());
        if(human.player.getBodyDamage()!=null)human.player.getBodyDamage().setOverallBodyHealth(v.health()*100);
        // A-Life owns decisions and observes native stats. Incoming damage still
        // projects the logical health, but must not reset unrelated native needs.
        if (!human.runsServerNpcRules) return;
        var stats=human.player.getStats();
        stats.set(CharacterStat.ENDURANCE,v.endurance());stats.set(CharacterStat.HUNGER,v.hunger());
        stats.set(CharacterStat.THIRST,v.thirst());stats.set(CharacterStat.FATIGUE,v.fatigue());
        stats.set(CharacterStat.PAIN,v.pain()*100);stats.set(CharacterStat.PANIC,v.fear()*100);
        stats.set(CharacterStat.SICKNESS,v.sickness());stats.set(CharacterStat.ZOMBIE_INFECTION,v.infection()*100);
    }
}
