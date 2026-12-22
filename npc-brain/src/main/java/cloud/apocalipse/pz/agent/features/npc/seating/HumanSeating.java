package cloud.apocalipse.pz.agent.features.npc.seating;

import java.util.*;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Token;

/** Immutable intent and execution handles. No actor, object, transport or behavioral policy. */
public interface HumanSeating {
    enum Status { RUNNING, SUCCEEDED, FAILED, CANCELLED }
    enum Phase { APPROACH, SIT_DOWN, SEATED, WAIT_EXIT, STAND_UP, FINISHED }
    record Request(Token target,String side,long durationMs,boolean allowRoomChange) {
        public Request(Token target,String side,long durationMs) {this(target,side,durationMs,false);}
        public Request {Objects.requireNonNull(target);
            if(!Set.of("Front","Left","Right").contains(side)||durationMs<1||durationMs>86_400_000L)throw new IllegalArgumentException("Invalid seating request");}
    }
    interface Execution { Status update(long now); void cancel(); default boolean seated(){return false;} }
    Execution begin(Request request,long now);
    /** Whether the actor is on a settled floor with a room in which it can try to rest. */
    default boolean restLocationAvailable() { return false; }
    default Execution beginGround(long durationMs,long now){return null;}
    HumanSeating UNSUPPORTED=(request,now)->null;
}
