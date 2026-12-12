package cloud.apocalipse.pz.agent.features.npc.groups;

import cloud.apocalipse.pz.agent.features.npc.brain.HumanActuator.MotionStatus;

/** World-thread observations; the existing serialized simulation movement adapter owns actuation. */
public interface SquadAssistPort {
    record Order(long sampledAt,SquadCombatCoordinator.Report report) { }
    Order observe();
    default boolean readyToRespond(){return true;}
    default boolean readyToEngage(){return true;}
    boolean approach(Order order,long now);
    MotionStatus updateApproach(long now);
    void stopApproach();
    default void transition(String phase,Order order) { }
    /** Renewed only while this execution owns an actual approach or combat session. */
    default void pursuit(Order order,long now,boolean active) { }
}
