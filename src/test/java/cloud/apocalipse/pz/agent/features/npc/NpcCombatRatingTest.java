package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.brain.*;
import cloud.apocalipse.pz.agent.features.npc.groups.*;
import cloud.apocalipse.pz.agent.features.npc.state.HumanState;
import cloud.apocalipse.pz.agent.features.npc.survival.*;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NpcCombatRatingTest {
    @Test void ratingHasFrontLoadedProgressAndReachesGuaranteedAccuracy() {
        assertEquals(50, CombatRating.DEFAULT.hitChance(50));
        assertEquals(0.5, new CombatRating(30, true).progress());
        assertEquals(66.67, new CombatRating(20, true).hitChance(50), 0.01);
        assertEquals(78.57, new CombatRating(40, true).hitChance(50), 0.01);
        assertEquals(96.43, new CombatRating(90, true).hitChance(50), 0.01);
        assertEquals(100, new CombatRating(100, true).hitChance(0));
        assertEquals(8, CombatRating.DEFAULT.perceptionRadius(8));
        assertEquals(16, new CombatRating(100, true).perceptionRadius(8));
        assertEquals(32, new CombatRating(100, true).perceptionRadius(30));
        assertThrows(IllegalArgumentException.class, () -> new CombatRating(101, true));
    }

    @Test void biteProtectionOnlyMatchesTheHitZombieIncarnationAndExpires() {
        var guard=new ZombieBiteGuard();
        long started=ms(100);
        long until=started+new CombatRating(40,true).attackFollowThroughNanos();
        assertFalse(guard.matches((short)11,101,started));
        guard.hit((short)11,101,until);
        assertTrue(guard.matches((short)11,101,started));
        assertTrue(guard.matches((short)11,101,until-1));
        assertFalse(guard.matches((short)12,102,started));
        assertFalse(guard.matches((short)11,102,started));
        assertFalse(guard.matches((short)11,101,until));
        guard.clear();
        assertFalse(guard.matches((short)11,101,started));
    }

    @Test void pistolOnlyBotUsesPistolUpCloseAndHonorsWindupAndRecoveryFloors() {
        var loadout = new Loadout();
        var fight = new HumanWeaponCombat(loadout, loadout, HumanWeaponCombat.Mode.AUTO,
            new CombatRating(100, false), () -> 1);
        fight.update(0);
        assertEquals(2, loadout.equipped);
        fight.update(ms(100));
        fight.update(ms(419));
        assertEquals(0, loadout.shots);
        fight.update(ms(420));
        assertEquals(1, loadout.shots);
        fight.update(ms(699));
        assertEquals(HumanWeaponCombat.Phase.RECOVER, fight.phase());
        fight.update(ms(700));
        fight.update(ms(1020));
        assertEquals(2, loadout.shots);
        fight.cancel(HumanCombat.Reason.PREEMPTED);
        assertFalse(loadout.aiming);
    }

    @Test void defaultPistolWindupKeepsItsExistingRandomizedEndpoints() {
        for (int roll = 0; roll <= 1; roll++) {
            int sample = roll;
            var loadout = new Loadout();
            var fight = new HumanWeaponCombat(loadout, loadout, HumanWeaponCombat.Mode.RANGED, () -> sample);
            fight.update(0);
            fight.update(ms(250));
            long firstShot = 250 + (sample == 0 ? 480 : 720);
            fight.update(ms(firstShot - 1));
            assertEquals(0, loadout.shots);
            fight.update(ms(firstShot));
            assertEquals(1, loadout.shots);
        }
    }

    @Test void withdrawalCompletesItsRouteAfterAllThreatsDisappear() {
        var survival = new SurvivalModule(SurvivalSettings.DEFAULT, new CombatRating(90, true));
        var actuator = new EscapeActuator();
        long start = ms(100);
        var crowd = java.util.stream.IntStream.range(0, 5).mapToObj(i ->
            new HumanSenses.Contact(new HumanSenses.Identity(HumanSenses.Kind.ZOMBIE, (short)i, i, 1),
                3, 0, 0, 9, start, start, true)).toList();
        survival.update(observe(start, crowd), actuator);
        assertEquals(SurvivalModule.Phase.ESCAPING, survival.phase());
        int routeStops = actuator.stops;
        survival.update(observe(ms(2200), List.of()), actuator);
        survival.update(observe(ms(8200), List.of()), actuator);
        assertEquals(SurvivalModule.Phase.ESCAPING, survival.phase());
        assertEquals(routeStops, actuator.stops);
        assertEquals(1, actuator.routes);
        actuator.motion = HumanActuator.MotionStatus.SUCCEEDED;
        survival.update(observe(ms(8300), List.of()), actuator);
        assertEquals(SurvivalModule.Phase.RECOVERING, survival.phase());
        survival.update(observe(ms(10400), List.of()), actuator);
        assertEquals(SurvivalModule.Phase.SAFE, survival.phase());
    }

    @Test void squadApproachesSharedContactBeforeRequiringLocalCombatTarget() {
        long start = ms(100);
        var reported = new HumanSenses.Identity(HumanSenses.Kind.ZOMBIE, (short)9, 19, 1);
        var local = new HumanSenses.Identity(HumanSenses.Kind.ZOMBIE, (short)9, 19, 2);
        var board = new SquadCombatCoordinator();
        var orders = board.update(start, List.of(
            new SquadCombatCoordinator.Member("spotter", "a", 8, 0, 0, true,
                new SquadCombatCoordinator.Threat(reported, 12, 0, 0, start)),
            new SquadCombatCoordinator.Member("helper", "b", 0, 0, 0, true, null)), java.util.Set.of());
        assertFalse(orders.containsKey("spotter"));
        var report = orders.get("helper");
        assertNotNull(report);
        class Assist implements SquadAssistPort {
            Order order = new Order(start, report);
            boolean running;
            public Order observe() { return order; }
            public boolean approach(Order request, long now) { running = true; return true; }
            public HumanActuator.MotionStatus updateApproach(long now) { return HumanActuator.MotionStatus.RUNNING; }
            public void stopApproach() { running = false; }
        }
        var port = new Assist();
        var assist = new SquadAssistModule(port);
        var requests = new java.util.ArrayList<HumanCombat.Request>();
        var actuator = new EscapeActuator() {
            @Override public HumanCombat.Port combat() {
                return (request, now) -> {
                    requests.add(request);
                    return HumanCombat.UNSUPPORTED.begin(request, now);
                };
            }
        };
        assist.update(observe(start, List.of()), actuator);
        assertTrue(port.running);
        assertTrue(requests.isEmpty());

        long next = ms(200);
        port.order = new SquadAssistPort.Order(next, report);
        assist.update(observe(next, List.of(new HumanSenses.Contact(local, 12, 0, 0, 9, next, next, true))), actuator);
        assertFalse(port.running);
        assertEquals(1, requests.size());
        assertEquals(local, requests.getFirst().target());
        assertEquals(HumanCombat.Template.SQUAD_ASSIST, requests.getFirst().template());
    }

    private static HumanObservation observe(long now, List<HumanSenses.Contact> contacts) {
        var frame = new HumanSenses.Frame(true, now, contacts, HumanSenses.Coverage.COMPLETE,
            HumanSenses.Coverage.COMPLETE, false, new HumanSenses.Work(0, 0, 0, 0, 0));
        return new HumanObservation(now, List.of(), true, HumanState.INITIAL, frame);
    }

    private static long ms(long value) { return value * 1_000_000L; }

    private static final class Loadout implements HumanCombatInventory, HumanWeaponCombat.Operations {
        int equipped, shots;
        boolean aiming;
        public List<Weapon> weapons() {
            return List.of(new Weapon(1, "Base.Crowbar", false, true, false, 2, 0, 0, ms(400), ms(800)),
                new Weapon(2, "Base.Pistol", true, true, false, 15, 15 - shots, 30, ms(600), ms(700)));
        }
        public boolean equip(int itemId) { equipped = itemId; return true; }
        public boolean spendRound(int itemId) { return itemId == 2; }
        public boolean reload(int itemId) { return false; }
        public double distance() { return 1; }
        public boolean defeated() { return false; }
        public HumanActuator.MotionStatus approach(Weapon weapon, long now) { return HumanActuator.MotionStatus.SUCCEEDED; }
        public boolean clearAttackLine(Weapon weapon) { return true; }
        public void face() { }
        public void stop() { }
        public void aim(boolean enabled) { aiming = enabled; }
        public boolean commit(Weapon weapon, long attackId, long now) { shots++; return true; }
    }

    private static class EscapeActuator implements HumanActuator {
        MotionStatus motion = MotionStatus.RUNNING;
        int stops, routes;
        public SurvivalPort survival() { return (threats, settings, now) -> { routes++; return true; }; }
        public MotionStatus updateMovement(long now) { return motion; }
        public void stopMoving() { stops++; }
        public boolean face(HumanObservation.Identity visitor) { return false; }
        public boolean startEmote(String name) { return false; }
        public void stopEmote() { }
        public boolean say(String text) { return false; }
        public boolean returnHome() { return false; }
    }
}
