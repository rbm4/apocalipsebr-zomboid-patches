package cloud.apocalipse.pz.agent.features.npc.rest;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import cloud.apocalipse.pz.agent.features.npc.brain.*;
import cloud.apocalipse.pz.agent.features.npc.dialogue.HumanLanguage;
import cloud.apocalipse.pz.agent.features.npc.furniture.*;
import cloud.apocalipse.pz.agent.features.npc.healing.HealingModule;
import cloud.apocalipse.pz.agent.features.npc.seating.HumanSeating;
import cloud.apocalipse.pz.agent.features.npc.walking.MovementRequest;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;

/** Night-only resting policy. Seating owns reservations, movement, and pose cleanup. */
public final class NightRestModule implements HumanModule {
    private static final long MAX_REST_MS = 86_400_000L;
    private static final TacticalIntent REST = new TacticalIntent(TacticalIntent.Objective.REST,
        TacticalIntent.Posture.RELAXED,null,false);
    private final int radius;
    private final int homeRadius;
    private final String returnSlot;
    private final Set<FurnitureSelector.Choice> refused = new HashSet<>();
    private HumanSeating.Execution seat;
    private FurnitureSelector.Choice chair;
    private boolean night, restLocationAvailable, announced, resting, suspended, stopped;
    private boolean returning, tryNearby, arrivedHome;
    private long retryAt, nextAnnouncement;
    public NightRestModule(int radius) { this(radius,0,"background"); }
    public NightRestModule(int radius, int homeRadius, String returnSlot) {
        this.radius=radius;
        this.homeRadius=homeRadius;
        this.returnSlot=returnSlot;
    }

    public static int homeRadius(Map<String,Long> parameters) {
        long value=parameters.getOrDefault("homeRadiusTiles",0L);
        if(parameters.size()>(parameters.containsKey("homeRadiusTiles")?1:0)||value<0||value>12)
            throw new IllegalArgumentException("Night rest home radius must be 0–12 tiles");
        return (int)value;
    }

    public static boolean isNightShift(float hour) { return hour >= 20 || hour < 7; }

    public FurnitureDemand furnitureDemand() {
        return new FurnitureDemand(Set.of(FurnitureAffordances.Kind.SIT),Math.max(radius,homeRadius),1000,homeRadius>0);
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
            tryNearby=false;
            arrivedHome=false;
        }
    }
    public boolean eligible(HumanObservation observation) {
        return !stopped&&!suspended&&night&&HealingModule.safe(observation,radius)
            &&(seat!=null||returning||observation.movementAvailable()
                &&(homeRadius>0||restLocationAvailable&&observation.nowNanos()>=retryAt));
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
        if(homeRadius>0&&seat==null){
            updateHomeRest(observation,actuator,now);
            return;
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

    private void updateHomeRest(HumanObservation observation,HumanActuator actuator,long now) {
        if(returning){
            var result=actuator.updateMovement(now);
            if(result==HumanActuator.MotionStatus.RUNNING)return;
            returning=false;
            arrivedHome=result==HumanActuator.MotionStatus.SUCCEEDED;
            tryNearby=result==HumanActuator.MotionStatus.FAILED&&!tryNearby;
            retryAt=now+2_000_000_000L;
            return;
        }
        if(now<retryAt)return;
        var world=actuator.taskWorld();
        var home=world.spawn();
        var here=world.position();
        if(home==null||here==null)return;
        retryAt=now+2_000_000_000L;
        if(world.positionSettled()&&(here.equals(home)||arrivedHome&&inHomeArea(home,here.x(),here.y(),here.z()))){
            arrivedHome=true;
            if(!restLocationAvailable||observation.position()==null)return;
            chair=FurnitureSelector.choose(observation.furniture(),FurnitureAffordances.Kind.SIT,
                observation.position(),now,refused,token -> inHomeArea(home,token.x(),token.y(),token.z()));
            if(chair!=null){
                seat=actuator.seating().begin(new HumanSeating.Request(chair.target(),chair.side(),MAX_REST_MS,true),now);
                if(seat!=null){
                    actuator.tactical(REST);
                    resting=true;
                }else refuseChair();
                return;
            }
            refused.clear();
            return;
        }
        var destination=tryNearby ? world.approach(home,here,Math.min(homeRadius,2)) : home;
        if(tryNearby&&here.equals(destination)&&world.positionSettled()){
            arrivedHome=true;
            return;
        }
        if(destination!=null&&!destination.equals(here)){
            returning=actuator.startMovement(new MovementRequest.To(destination,returnSlot),now);
            if(returning)return;
        }
        tryNearby=!tryNearby;
        refused.clear();
    }

    private boolean inHomeArea(Point home,int x,int y,int z) {
        long dx=(long)x-home.x(),dy=(long)y-home.y();
        return z==home.z()&&dx*dx+dy*dy<=(long)homeRadius*homeRadius;
    }
    private void refuseChair() {
        if(chair==null)return;
        if(refused.size()>=96)refused.clear();
        refused.add(chair);chair=null;
    }
    public void interrupt(long now,HumanActuator actuator) {
        if(returning){actuator.stopMoving();returning=false;}
        if(seat!=null){seat.cancel();seat=null;}
        chair=null;
        if(resting){actuator.tactical(TacticalIntent.NONE);resting=false;}
    }
    public void suspend(long now,HumanActuator actuator){suspended=true;interrupt(now,actuator);}
    public void resume(HumanObservation.Identity visitor,long now,HumanActuator actuator){suspended=false;}
    public void stop(long now,HumanActuator actuator){stopped=true;interrupt(now,actuator);}
}
