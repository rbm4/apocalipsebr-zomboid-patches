package cloud.apocalipse.pz.agent.features.npc.survival;

import cloud.apocalipse.pz.agent.features.npc.brain.*;
import java.util.List;
import java.util.Objects;
import static cloud.apocalipse.pz.agent.features.npc.brain.HumanActuator.MotionStatus.*;
import static cloud.apocalipse.pz.agent.features.npc.brain.HumanCombat.*;

/** Escape stays the objective while guarded movement, opening creation and recovery change tactics. */
public final class SurvivalModule implements HumanModule {
    public enum Phase { SAFE, ESCAPING, RECOVERING, CORNERED, CREATE_OPENING }
    private static final class WithdrawalPlan {
        private final long started;
        private long routeDeadline;
        private List<HumanSenses.Contact> threats=List.of();
        private long nextExpiry=Long.MAX_VALUE;

        WithdrawalPlan(long started){this.started=started;}
        void observe(List<HumanSenses.Contact> current,long now){
            if(!current.isEmpty())remember(current);
            else if(now>=nextExpiry)remember(threats.stream()
                .filter(c->now>=c.lastSeenNanos()&&now-c.lastSeenNanos()<HumanContactMemory.RETENTION_NANOS).toList());
        }
        void remember(List<HumanSenses.Contact> contacts){
            threats=contacts;
            nextExpiry=Long.MAX_VALUE;
            for(var contact:contacts)nextExpiry=Math.min(nextExpiry,contact.lastSeenNanos()+HumanContactMemory.RETENTION_NANOS);
        }
    }
    private final SurvivalSettings settings;
    private final CombatRating rating;
    private WithdrawalPlan withdrawal;
    private final HumanEngagement.Selector selector=new HumanEngagement.Selector();
    private Phase phase=Phase.SAFE;
    private boolean stopped,suspended;
    private int failedAttempts;
    private long nextAttempt,nextDefense,openingUntil,openingRetryAt,clearSince=Long.MIN_VALUE,controlledSince=Long.MIN_VALUE;
    private Execution defense;
    private boolean externalDefense;
    private cloud.apocalipse.pz.agent.features.npc.healing.HealingModule healing;
    public void bindHealing(cloud.apocalipse.pz.agent.features.npc.healing.HumanHealingPort port,cloud.apocalipse.pz.agent.features.npc.healing.HealingSettings settings){
        if(healing!=null)throw new IllegalStateException("Healing already bound");
        healing=new cloud.apocalipse.pz.agent.features.npc.healing.HealingModule(settings);healing.bind(port);
    }
    private HumanModule recoveryMovement;
    /** Fresh per-actor movement policy composed by group registration, not a second runtime selection. */
    public void bindRecoveryMovement(HumanModule module){
        if(recoveryMovement!=null)throw new IllegalStateException("Recovery movement already bound");
        recoveryMovement=java.util.Objects.requireNonNull(module);
    }
    private void stopRecovery(long now,HumanActuator actuator){if(recoveryMovement!=null)recoveryMovement.interrupt(now,actuator);}
    private HumanSenses.Identity defended;
    public SurvivalModule(SurvivalSettings settings){this(settings,CombatRating.DEFAULT);}
    public SurvivalModule(SurvivalSettings settings,CombatRating rating){
        this.settings=Objects.requireNonNull(settings);this.rating=Objects.requireNonNull(rating);
    }
    private long retryDelay(){return rating.duration(settings.retryMs()*1_000_000L,500_000_000L);}
    public Phase phase(){return phase;}
    public SurvivalSettings settings(){return settings;}
    public boolean available(){return !stopped;}
    public boolean emergency(HumanObservation o){
        return !stopped&&!o.state().dead()&&(phase!=Phase.SAFE||ThreatAssessment.assess(o,settings).pressured());
    }
    public boolean eligible(HumanObservation o){
        return !suspended&&emergency(o);
    }
    private void transition(Phase value,String reason,ThreatAssessment facts,HumanActuator actuator){
        if(phase==value)return;phase=value;actuator.survival().transition(value.name(),reason,facts.nearby(),facts.allies(),facts.crowdLimit());
    }
    private void cancelDefense(){if(defense!=null){defense.cancel(Reason.PREEMPTED);defense=null;defended=null;}}
    private static final HumanEngagement.Policy PERSONAL_DEFENSE=(o,c,settings)->{
        long age=o.nowNanos()-o.senses().sampledAtNanos();
        return !o.state().dead()&&!o.state().injuries().immobile()&&!o.state().injuries().downed()
            &&c.identity().kind()==HumanSenses.Kind.ZOMBIE&&c.visible()&&o.senses().sampled()
            &&age>=0&&age<=settings.maxSampleAgeNanos()&&o.senses().zombies()!=HumanSenses.Coverage.UNAVAILABLE
            ?HumanEngagement.Choice.ENGAGE:HumanEngagement.Choice.IGNORE;
    };
    private HumanSenses.Contact target(HumanObservation o,HumanActuator actuator){
        var selection=selector.preview(o,PERSONAL_DEFENSE,HumanEngagement.Settings.DEFAULT);
        if(phase==Phase.CREATE_OPENING){
            var candidates=o.senses().contacts().stream().filter(c->c.distanceSquared()<=2.25
                &&PERSONAL_DEFENSE.evaluate(o,c,HumanEngagement.Settings.DEFAULT)==HumanEngagement.Choice.ENGAGE).toList();
            var blocker=actuator.survival().openingTarget(candidates);
            if(blocker!=null&&candidates.contains(blocker))selection=new HumanEngagement.Selection(blocker,HumanEngagement.Choice.ENGAGE);
        }
        selector.retain(selection);return selection.target();
    }
    private void publish(HumanActuator actuator,HumanSenses.Contact target){publish(actuator,target,false);}
    private void publish(HumanActuator actuator,HumanSenses.Contact target,boolean covering){
        var objective=phase==Phase.CREATE_OPENING?TacticalIntent.Objective.CREATE_OPENING
            :phase==Phase.RECOVERING?TacticalIntent.Objective.RECOVER:TacticalIntent.Objective.ESCAPE;
        boolean close=target!=null&&target.visible()&&(target.distanceSquared()<=2.25||covering);
        actuator.tactical(new TacticalIntent(objective,close?TacticalIntent.Posture.GUARDED:
            phase==Phase.ESCAPING?TacticalIntent.Posture.FLEEING:TacticalIntent.Posture.RELAXED,
            close?target.identity():null,failedAttempts>=2&&!covering));
    }
    private boolean defend(HumanObservation o,HumanActuator actuator,HumanSenses.Contact target,boolean external){
        if(target==null||!target.visible()||target.distanceSquared()>(phase==Phase.RECOVERING?49:2.25)){cancelDefense();return false;}
        external=true; // Survival always owns movement; defense may fire but never pursue or cancel the route.
        if(defense!=null&&(!target.identity().equals(defended)||externalDefense!=external)){cancelDefense();nextDefense=o.nowNanos();}
        if(defense==null&&o.nowNanos()>=nextDefense){
            defended=target.identity();externalDefense=external;
            defense=actuator.combat().begin(new Request(defended,Template.SURVIVAL_DEFENSE,external),o.nowNanos());
        }
        if(defense==null)return false;
        var result=defense.update(o.nowNanos());
        if(!result.terminal())return false;
        defense=null;defended=null;nextDefense=o.nowNanos()+rating.duration(Math.min(settings.retryMs(),300)*1_000_000L,100_000_000L);
        return result.status()==Status.COMPLETED;
    }
    private void failed(long now,String reason,ThreatAssessment facts,HumanActuator actuator){
        failedAttempts++;
        // A landed strike does not prove that a route has opened. Hold the tactic
        // for at least two seconds before allowing a strike to shorten its four-second window.
        if(failedAttempts>=2){openingRetryAt=now+rating.duration(2_000_000_000L,750_000_000L);openingUntil=now+rating.duration(4_000_000_000L,1_500_000_000L);nextAttempt=openingUntil;nextDefense=now;
            transition(Phase.CREATE_OPENING,"repeated_"+reason,facts,actuator);}
        else {nextAttempt=now+retryDelay();transition(Phase.CORNERED,reason,facts,actuator);}
    }
    public void update(HumanObservation o,HumanActuator actuator){
        if(!eligible(o))return;
        long now=o.nowNanos();var facts=ThreatAssessment.assess(o,settings);
        if(phase==Phase.SAFE){withdrawal=new WithdrawalPlan(now);nextAttempt=now;failedAttempts=0;clearSince=controlledSince=Long.MIN_VALUE;
            transition(Phase.RECOVERING,facts.pressure(),facts,actuator);}
        withdrawal.observe(facts.threats(),now);
        boolean clear=facts.reliable()&&facts.nearest()>settings.safeDistance()*settings.safeDistance()&&!facts.pressured();
        if(clear){if(clearSince==Long.MIN_VALUE)clearSince=now;}else clearSince=Long.MIN_VALUE;
        boolean imminent=facts.nearest()<=HumanCombatTactics.IMMEDIATE_RANGE*HumanCombatTactics.IMMEDIATE_RANGE;
        var vitals=o.state().vitals();
        boolean supported=facts.allies()>0&&!facts.pressured()&&vitals.health()>=settings.reengageHealth()
            &&vitals.endurance()>=settings.reengageEndurance();
        boolean controlled=facts.reliable()&&!facts.pressured()&&(!imminent||supported);
        if(controlled){if(controlledSince==Long.MIN_VALUE)controlledSince=now;}else controlledSince=Long.MIN_VALUE;
        if(phase!=Phase.ESCAPING&&(clearSince!=Long.MIN_VALUE&&now-clearSince>=settings.safeHoldMs()*1_000_000L
            ||controlledSince!=Long.MIN_VALUE&&now-controlledSince>=Math.max(settings.safeHoldMs(),settings.minimumRetreatMs())*1_000_000L)
            &&now-withdrawal.started>=settings.minimumRetreatMs()*1_000_000L&&vitals.health()>=settings.reengageHealth()&&vitals.endurance()>=settings.reengageEndurance()){
            stopRecovery(now,actuator);
            if(healing!=null)healing.interrupt(now,actuator);
            cancelDefense();actuator.stopMoving();actuator.tactical(TacticalIntent.NONE);failedAttempts=0;
            withdrawal=null;transition(Phase.SAFE,"recovered",facts,actuator);return;
        }
        // One incomplete/briefly clear observation must not abort escape and reset
        // the route again on the next pressured sample. Require sustained relief.
        boolean reliefHeld=controlledSince!=Long.MIN_VALUE&&now-controlledSince>=1_000_000_000L;
        if(reliefHeld&&phase!=Phase.RECOVERING&&phase!=Phase.ESCAPING){
            cancelDefense();actuator.stopMoving();failedAttempts=0;nextAttempt=now;openingUntil=now;
            transition(Phase.RECOVERING,"pressure_relieved",facts,actuator);
        }
        var target=target(o,actuator);
        boolean covering=phase==Phase.RECOVERING&&facts.reliable()&&!facts.pressured()&&(!imminent||supported)&&target!=null&&target.visible()
            &&target.distanceSquared()<=49&&vitals.health()>=settings.reengageHealth()&&vitals.endurance()>=settings.reengageEndurance();
        publish(actuator,target,covering);
        if(healing!=null){
            if(phase==Phase.RECOVERING&&healing.eligible(o)){
                stopRecovery(now,actuator);cancelDefense();healing.update(o,actuator);return;
            }
            healing.interrupt(now,actuator);
        }
        // The recovery latch need not silence a healthy shooter with personal clearance.
        if(covering){
            stopRecovery(now,actuator);actuator.stopMoving();
            defend(o,actuator,target,true);return;
        }
        if(phase==Phase.RECOVERING&&recoveryMovement!=null&&!imminent
            &&cloud.apocalipse.pz.agent.features.npc.healing.HealingModule.safe(o,settings.safeDistance())){
            cancelDefense();actuator.tactical(TacticalIntent.NONE);
            if(recoveryMovement.eligible(o))recoveryMovement.update(o,actuator);
            else stopRecovery(now,actuator);
            return;
        }
        stopRecovery(now,actuator);
        if(phase==Phase.ESCAPING){
            var result=actuator.updateMovement(now);
            String problem=result==FAILED?"route_failed":result==SUCCEEDED?null:now>=withdrawal.routeDeadline?"route_timeout":actuator.survival().routeProblem(now);
            if(result==RUNNING&&problem==null){defend(o,actuator,target,true);publish(actuator,target);return;}
            if(result!=SUCCEEDED)actuator.survival().failed("route_timeout".equals(problem),now);
            actuator.stopMoving();
            if(result==SUCCEEDED){failedAttempts=0;nextAttempt=now+retryDelay();transition(Phase.RECOVERING,"arrived",facts,actuator);}
            else failed(now,problem,facts,actuator);
        }
        if(phase==Phase.CREATE_OPENING&&now>=openingUntil)transition(Phase.CORNERED,"opening_window_ended",facts,actuator);
        boolean nearby=imminent&&!supported||facts.pressured()&&!withdrawal.threats.isEmpty();
        if(nearby&&now>=nextAttempt&&phase!=Phase.CREATE_OPENING){
            // Defensive attacks own no movement; a route retry must not restart their windup.
            actuator.stopMoving();publish(actuator,target);
            if(o.movementAvailable()&&!o.state().injuries().immobile()&&!o.state().injuries().downed()
                &&actuator.survival().escape(withdrawal.threats,settings,now,failedAttempts>=2)){
                withdrawal.routeDeadline=now+settings.routeTimeoutMs()*1_000_000L;
                transition(Phase.ESCAPING,"route_started",facts,actuator);publish(actuator,target);return;
            }
            failed(now,"no_safe_route",facts,actuator);
        }
        target=target(o,actuator);publish(actuator,target);
        if(nearby){if(defend(o,actuator,target,false)&&phase==Phase.CREATE_OPENING&&now>=openingRetryAt){openingUntil=now;nextAttempt=now;}}
        else {cancelDefense();transition(Phase.RECOVERING,"threat_separated",facts,actuator);}
        publish(actuator,target);
    }
    public void interrupt(long now,HumanActuator actuator){
        stopRecovery(now,actuator);
        if(healing!=null)healing.interrupt(now,actuator);
        cancelDefense();selector.clear();actuator.stopMoving();actuator.tactical(TacticalIntent.NONE);
        if(phase!=Phase.SAFE){phase=Phase.RECOVERING;withdrawal.remember(List.of());}clearSince=controlledSince=Long.MIN_VALUE;nextAttempt=now;
    }
    public void suspend(long now,HumanActuator actuator){suspended=true;interrupt(now,actuator);}
    public void resume(HumanObservation.Identity visitor,long now,HumanActuator actuator){suspended=false;clearSince=controlledSince=Long.MIN_VALUE;nextAttempt=now;}
    public void stop(long now,HumanActuator actuator){stopped=true;interrupt(now,actuator);withdrawal=null;phase=Phase.SAFE;}
}
