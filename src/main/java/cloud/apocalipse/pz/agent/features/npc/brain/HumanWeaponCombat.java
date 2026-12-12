package cloud.apocalipse.pz.agent.features.npc.brain;

import java.util.Objects;
import java.util.function.DoubleSupplier;
import java.util.concurrent.ThreadLocalRandom;
import static cloud.apocalipse.pz.agent.features.npc.brain.HumanCombat.*;

/** Per-engagement phase engine. Only ports access items, movement, packets and native hits. */
public final class HumanWeaponCombat implements Execution {
    public enum Mode { AUTO, MELEE, RANGED }
    public enum Phase { SELECT, EQUIP, APPROACH, WINDUP, RELOAD, RECOVER, FINISHED }
    public interface Operations {
        default boolean canAttackMoving(){return false;}
        double distance();
        boolean defeated();
        HumanActuator.MotionStatus approach(HumanCombatInventory.Weapon weapon,long now);
        boolean clearAttackLine(HumanCombatInventory.Weapon weapon);
        void face();
        void stop();
        void aim(boolean enabled);
        boolean commit(HumanCombatInventory.Weapon weapon,long attackId,long now);
        /** Defensive footwork only: never closes distance during windup/recovery. */
        default boolean reposition(HumanCombatInventory.Weapon weapon,long now,boolean recovering){return false;}
    }
    private final HumanCombatInventory inventory;
    private final Operations operations;
    private final Mode mode;
    private final CombatRating rating;
    private final DoubleSupplier random;
    private Phase phase=Phase.SELECT;
    private HumanCombatInventory.Weapon weapon;
    private long deadline,attackId,movementUnlock;
    private Result result=new Result(Status.RUNNING,Reason.NONE);
    public HumanWeaponCombat(HumanCombatInventory inventory,Operations operations,Mode mode){
        this(inventory,operations,mode,CombatRating.DEFAULT);
    }
    public HumanWeaponCombat(HumanCombatInventory inventory,Operations operations,Mode mode,CombatRating rating){
        this(inventory,operations,mode,rating,()->ThreadLocalRandom.current().nextDouble());
    }
    public HumanWeaponCombat(HumanCombatInventory inventory,Operations operations,Mode mode,DoubleSupplier random){
        this(inventory,operations,mode,CombatRating.DEFAULT,random);
    }
    public HumanWeaponCombat(HumanCombatInventory inventory,Operations operations,Mode mode,CombatRating rating,DoubleSupplier random){
        this.rating=Objects.requireNonNull(rating);
        this.inventory=Objects.requireNonNull(inventory);this.operations=Objects.requireNonNull(operations);this.mode=Objects.requireNonNull(mode);this.random=Objects.requireNonNull(random);
    }
    private long varied(long base){return Math.max(100_000_000L,(long)(base*(.8+.4*Math.clamp(random.getAsDouble(),0,1))));}
    public Phase phase(){return phase;}
    private HumanCombatInventory.Weapon select(){
        var available=inventory.weapons().stream().filter(w->w.usable()&&(w.ranged()||rating.meleeEnabled())).toList();
        var melee=available.stream().filter(w->!w.ranged()).findFirst().orElse(null);
        var ranged=available.stream().filter(w->w.ranged()&&(w.rounds()>0||w.reserve()>0)).findFirst().orElse(null);
        return switch(mode){case MELEE->melee;case RANGED->ranged;case AUTO->operations.distance()>3&&ranged!=null?ranged:melee!=null?melee:ranged;};
    }
    public Result update(long now){
        if(result.terminal())return result;
        if(operations.defeated())return finish(Status.COMPLETED,Reason.NONE);
        if(phase==Phase.SELECT){
            weapon=select();if(weapon==null)return finish(Status.FAILED,Reason.NO_WEAPON);
            if(!inventory.equip(weapon.itemId()))return finish(Status.FAILED,Reason.NO_WEAPON);
            operations.stop();operations.aim(true);phase=Phase.EQUIP;deadline=now+rating.duration(250_000_000L,100_000_000L);return result;
        }
        var current=inventory.weapons().stream().filter(w->w.itemId()==weapon.itemId()&&w.usable()).findFirst().orElse(null);
        if(current==null){operations.stop();operations.aim(false);phase=Phase.SELECT;return result;}
        weapon=current;
        if(phase==Phase.EQUIP){if(now<deadline){if(operations.canAttackMoving())operations.reposition(weapon,now,true);return result;}phase=Phase.APPROACH;}
        if(phase==Phase.RECOVER){
            if(now<deadline){
                if(now>=movementUnlock||operations.canAttackMoving())operations.reposition(weapon,now,true);
                return result;
            }
            phase=Phase.APPROACH;
        }
        if(phase==Phase.RELOAD){
            if(now<deadline){if(operations.canAttackMoving())operations.reposition(weapon,now,true);return result;}
            // Commit once; cancellation before this point changes no ammunition.
            phase=Phase.APPROACH;
            if(!inventory.reload(weapon.itemId())){phase=Phase.SELECT;if(mode==Mode.RANGED)return finish(Status.FAILED,Reason.NO_AMMO);}
            return result;
        }
        if(phase==Phase.APPROACH){
            if(weapon.ranged()&&(weapon.rounds()==0||weapon.jammed())){
                if(weapon.reserve()==0&&weapon.rounds()==0){phase=Phase.SELECT;return mode==Mode.RANGED?finish(Status.FAILED,Reason.NO_AMMO):result;}
                operations.stop();operations.aim(true);phase=Phase.RELOAD;deadline=now+1_500_000_000L;return result;
            }
            var status=operations.approach(weapon,now);
            if(status==HumanActuator.MotionStatus.FAILED)return finish(Status.FAILED,Reason.UNREACHABLE);
            if(status==HumanActuator.MotionStatus.RUNNING&&(!operations.canAttackMoving()||operations.distance()>weapon.reach()||!operations.clearAttackLine(weapon)))return result;
            if(status!=HumanActuator.MotionStatus.RUNNING)operations.stop();operations.face();operations.aim(true);phase=Phase.WINDUP;deadline=now+rating.duration(varied(weapon.windupNanos()),weapon.ranged()?320_000_000L:240_000_000L);return result;
        }
        if(phase==Phase.WINDUP){
            if(operations.reposition(weapon,now,false)&&!operations.canAttackMoving()){phase=Phase.APPROACH;return result;}
            operations.face();
            if(operations.distance()>weapon.reach()||!operations.clearAttackLine(weapon)){phase=Phase.APPROACH;return result;}
            if(now<deadline)return result;
            // Enter recovery BEFORE side effects. Polling/cancellation cannot replay a committed strike.
            phase=Phase.RECOVER;deadline=now+rating.duration(varied(weapon.recoveryNanos()),weapon.ranged()?280_000_000L:320_000_000L);movementUnlock=now+rating.attackFollowThroughNanos();long strike=++attackId;
            if(weapon.ranged()&&!inventory.spendRound(weapon.itemId())){phase=Phase.APPROACH;return result;}
            if(!operations.commit(weapon,strike,now))return finish(Status.FAILED,Reason.BACKEND_FAILURE);
            if(operations.defeated())return finish(Status.COMPLETED,Reason.NONE);
        }
        return result;
    }
    private Result finish(Status status,Reason reason){
        result=new Result(status,reason);phase=Phase.FINISHED;
        try{operations.stop();}finally{operations.aim(false);}
        return result;
    }
    public void cancel(Reason reason){if(!result.terminal())finish(Status.CANCELLED,reason);}
}
