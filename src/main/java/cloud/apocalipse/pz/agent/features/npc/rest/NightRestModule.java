package cloud.apocalipse.pz.agent.features.npc.rest;

import java.util.HashSet;
import java.util.Set;
import cloud.apocalipse.pz.agent.features.npc.brain.*;
import cloud.apocalipse.pz.agent.features.npc.dialogue.HumanLanguage;
import cloud.apocalipse.pz.agent.features.npc.furniture.*;
import cloud.apocalipse.pz.agent.features.npc.healing.HealingModule;
import cloud.apocalipse.pz.agent.features.npc.seating.HumanSeating;

/** Night-only resting policy. Seating owns reservations, movement, and pose cleanup. */
public final class NightRestModule implements HumanModule {
    private static final long MAX_REST_MS = 86_400_000L;
    private static final TacticalIntent REST = new TacticalIntent(TacticalIntent.Objective.REST,
        TacticalIntent.Posture.RELAXED,null,false);
    private final int radius;
    private final Set<FurnitureSelector.Choice> refused = new HashSet<>();
    private HumanSeating.Execution seat;
    private FurnitureSelector.Choice chair;
    private boolean night, restLocationAvailable, announced, resting, suspended, stopped;
    private long retryAt, nextAnnouncement;
    public NightRestModule(int radius) { this.radius=radius; }

    public static boolean isNightShift(float hour) { return hour >= 20 || hour < 7; }

    public FurnitureDemand furnitureDemand() {
        return new FurnitureDemand(Set.of(FurnitureAffordances.Kind.SIT),radius,1000);
    }
    public boolean available() { return !stopped; }
    public void monitor(HumanObservation observation,HumanActuator actuator) {
        boolean current=actuator.nightShift();
        restLocationAvailable = current && seat == null && actuator.seating().restLocationAvailable();
        if(current!=night) {
            night=current;
            announced=false;
            nextAnnouncement=retryAt=observation.nowNanos();
            refused.clear();
        }
    }
    public boolean eligible(HumanObservation observation) {
        return !stopped&&!suspended&&night&&HealingModule.safe(observation,radius)
            &&(seat!=null||restLocationAvailable&&observation.movementAvailable()&&observation.nowNanos()>=retryAt);
    }
    public void update(HumanObservation observation,HumanActuator actuator) {
        if(!eligible(observation))return;
        long now=observation.nowNanos();
        if(!announced&&now>=nextAnnouncement) {
            String text=HumanLanguage.text("NPC_NightRest_Start");
            nextAnnouncement=now+5_000_000_000L;
            if(text!=null) {
                var speech=new HumanActionExecution(new HumanAction.Say(text));
                speech.update(now,actuator);
                announced=speech.status()==HumanActionExecution.Status.SUCCEEDED;
            }
        }
        if(seat==null) {
            if(!resting){actuator.tactical(REST);resting=true;}
            chair=observation.position()==null?null:FurnitureSelector.choose(observation.furniture(),
                FurnitureAffordances.Kind.SIT,observation.position(),now,refused);
            if(chair!=null) {
                seat=actuator.seating().begin(new HumanSeating.Request(chair.target(),chair.side(),MAX_REST_MS),now);
                if(seat==null){refuseChair();}
            }
            if(seat==null)seat=actuator.seating().beginGround(MAX_REST_MS,now);
        }
        if(seat==null||seat.update(now)!=HumanSeating.Status.RUNNING) {
            refuseChair();
            interrupt(now,actuator);
            retryAt=now+2_000_000_000L;
        }
    }
    private void refuseChair() {
        if(chair==null)return;
        if(refused.size()>=96)refused.clear();
        refused.add(chair);chair=null;
    }
    public void interrupt(long now,HumanActuator actuator) {
        if(seat!=null){seat.cancel();seat=null;}
        chair=null;
        if(resting){actuator.tactical(TacticalIntent.NONE);resting=false;}
    }
    public void suspend(long now,HumanActuator actuator){suspended=true;interrupt(now,actuator);}
    public void resume(HumanObservation.Identity visitor,long now,HumanActuator actuator){suspended=false;}
    public void stop(long now,HumanActuator actuator){stopped=true;interrupt(now,actuator);}
}
