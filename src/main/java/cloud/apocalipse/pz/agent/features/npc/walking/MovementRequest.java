package cloud.apocalipse.pz.agent.features.npc.walking;

import java.util.Objects;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanProfile;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementModifiers.Pace;

/** Intent from an objective/module to navigation. Execution progress stays in the actor's movement service. */
public sealed interface MovementRequest {
    /** Local movement may leave patrol territory, but is bounded around an explicit center. */
    record Nearby(WalkingPatternSpec.Point destination,WalkingPatternSpec.Point center,int radius) implements MovementRequest {
        public Nearby {Objects.requireNonNull(destination);Objects.requireNonNull(center);
            if(radius<1||radius>8||destination.z()!=center.z()||Math.abs((long)destination.x()-center.x())>radius
                ||Math.abs((long)destination.y()-center.y())>radius)throw new IllegalArgumentException("Invalid local destination");}
    }
    record Pattern(String slot) implements MovementRequest {
        public Pattern { HumanProfile.identifier(slot); }
    }
    record To(WalkingPatternSpec.Point destination, String slot,boolean partialLeg,
              boolean returnToArea,java.util.List<WalkingPatternSpec.Point> companions, Pace pace,
              boolean passNpcBodies) implements MovementRequest {
        public To(WalkingPatternSpec.Point destination,String slot,boolean partialLeg,
                  boolean returnToArea,java.util.List<WalkingPatternSpec.Point> companions,Pace pace) {
            this(destination,slot,partialLeg,returnToArea,companions,pace,false);
        }
        public static To corpseCleanup(WalkingPatternSpec.Point destination,String slot) {
            return new To(destination,slot,false,false,java.util.List.of(),Pace.WALK,true);
        }
        public To(WalkingPatternSpec.Point destination,String slot,boolean partialLeg,
                  boolean returnToArea,java.util.List<WalkingPatternSpec.Point> companions) {
            this(destination,slot,partialLeg,returnToArea,companions,Pace.WALK);
        }
        public To(WalkingPatternSpec.Point destination,Pace pace){this(destination,"background",false,false,java.util.List.of(),pace);}
        public To(WalkingPatternSpec.Point destination,String slot,boolean partialLeg){this(destination,slot,partialLeg,false,java.util.List.of());}
        public To(WalkingPatternSpec.Point destination,String slot){this(destination,slot,false);}
        public To(WalkingPatternSpec.Point destination){this(destination,"background");}
        public To { Objects.requireNonNull(destination); Objects.requireNonNull(pace); HumanProfile.identifier(slot);companions=java.util.List.copyOf(companions);
            if(companions.size()>7||companions.stream().anyMatch(p->p.z()!=destination.z()))throw new IllegalArgumentException("Invalid companion bounds"); }
    }
}
