package cloud.apocalipse.pz.agent.features.npc.brain;

import java.util.Objects;
import java.util.function.DoubleSupplier;

/** Local spacing policy. Each engagement owns reaction sampling and retreat cooldowns. */
public final class HumanCombatTactics {
    public static final double IMMEDIATE_RANGE=1.75;
    public enum Maneuver { HOLD, CLOSE, WAIT_TO_WITHDRAW, WITHDRAW }
    public record Order(Maneuver maneuver,float minimum,float maximum) { }
    private final DoubleSupplier random;
    private final CombatRating rating;
    private long nextDecision,nextRetreat;
    private long nextEmergency;
    private boolean emergencySampled;
    private boolean emergencyPending;
    private long emergencyAt;
    private boolean sampled;
    private int weaponId;
    private Order order;
    public HumanCombatTactics(DoubleSupplier random){this(random,CombatRating.DEFAULT);}
    public HumanCombatTactics(DoubleSupplier random,CombatRating rating){
        this.random=Objects.requireNonNull(random);this.rating=Objects.requireNonNull(rating);
    }
    public static float minimum(HumanCombatInventory.Weapon weapon){
        return weapon.ranged()?Math.min(4.5F,weapon.reach()*.45F):weapon.reach()*.55F;
    }
    public static float maximum(HumanCombatInventory.Weapon weapon){
        return weapon.ranged()?Math.min(7F,weapon.reach()*.8F):weapon.reach()*.9F;
    }
    private long delay(long minimum,long spread){return minimum+(long)(Math.clamp(random.getAsDouble(),0,1)*spread);}
    private long reactionDelay(){return rating.duration(delay(200_000_000L,300_000_000L),100_000_000L);}
    public Order update(HumanCombatInventory.Weapon weapon,double distance,boolean clear,boolean recovering,long now){
        return update(weapon,distance,clear,recovering,Double.POSITIVE_INFINITY,now);
    }
    public Order update(HumanCombatInventory.Weapon weapon,double distance,boolean clear,boolean recovering,double nearestThreat,long now){
        float min=minimum(weapon),max=maximum(weapon);
        boolean crowded = nearestThreat <= IMMEDIATE_RANGE;
        if (crowded && !emergencyPending && (!emergencySampled || now >= nextEmergency)) {
            emergencyPending = true;
            emergencyAt = now + reactionDelay();
            sampled = true;
            weaponId = weapon.itemId();
            order = new Order(Maneuver.WAIT_TO_WITHDRAW, min, max);
        }
        if (emergencyPending) {
            if (!crowded) {
                emergencyPending = false;
                nextDecision = now;
            } else if (now < emergencyAt) {
                return order;
            } else {
                emergencyPending = false;
                emergencySampled = true;
                nextEmergency = now + 500_000_000L;
                nextRetreat = now + delay(1_600_000_000L,800_000_000L);
                nextDecision = now + rating.duration(300_000_000L,100_000_000L);
                order = new Order(Maneuver.WITHDRAW,min,max);
                return order;
            }
        }
        if(!sampled||weaponId!=weapon.itemId()){
            weaponId=weapon.itemId();
            sampled=true;nextDecision=now+reactionDelay();
            // A surprised actor does not instantly dodge a target already in its personal space.
            order=new Order(distance>max||!clear?Maneuver.CLOSE:Maneuver.HOLD,min,max);
            return order;
        }
        if(now<nextDecision)return order;
        nextDecision=now+reactionDelay();
        float pressure=recovering&&!weapon.ranged()?weapon.reach()*.85F:min;
        Maneuver maneuver;
        if(distance<pressure&&now>=nextRetreat){
            maneuver=Maneuver.WITHDRAW;nextRetreat=now+delay(1_600_000_000L,800_000_000L);
        }else maneuver=distance>max||!clear?Maneuver.CLOSE:Maneuver.HOLD;
        order=new Order(maneuver,min,max);return order;
    }
}
