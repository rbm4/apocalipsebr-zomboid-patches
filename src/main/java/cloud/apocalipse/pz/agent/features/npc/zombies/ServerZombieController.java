package cloud.apocalipse.pz.agent.features.npc.zombies;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.npcbridge.CompanionZombies;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import cloud.apocalipse.pz.agent.features.npc.zombies.ZombieVictimPort.Victim;
import cloud.apocalipse.pz.agent.features.npc.HumanLog;
import zombie.SandboxOptions;
import zombie.ai.states.AttackNetworkState;
import zombie.ai.states.AttackState;
import zombie.ai.states.LungeNetworkState;
import zombie.ai.states.LungeState;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.core.raknet.UdpConnection;
import zombie.characters.IsoGameCharacter;
import zombie.core.skinnedmodel.advancedanimation.AnimationVariableSource;
import zombie.debug.DebugOptions;
import zombie.network.GameServer;
import zombie.network.ServerMap;
import zombie.network.NetworkVariables.ZombieState;
import zombie.network.packets.character.ZombiePacket;
import zombie.popman.NetworkZombieManager;

/** Main simulation thread only. A null connection plus a live session means server authority. */
public final class ServerZombieController {
    private static final ServerZombieController INSTANCE=new ServerZombieController();
    private static final boolean ENABLED=Boolean.parseBoolean(AgentConfiguration.systemProperty(AgentConfiguration.NPC_ARG_APOCBR_NPC_ZOMBIECONTROL,"true"));
    private static final boolean NATIVE_SIMULATION=AgentConfiguration.booleanProperty(AgentConfiguration.NPC_NATIVE_ZOMBIE_SIMULATION);
    private static final int MAX_SESSIONS=128, MAX_OBSERVATIONS=512;
    private final IdentityHashMap<IsoZombie,ServerZombieSession> sessions=new IdentityHashMap<>();
    private static final long HANDOFF_RELAY_NANOS = 200_000_000L;
    private static final long OWNER_PURSUIT_FRESH_NANOS = 500_000_000L;
    private final IdentityHashMap<IsoZombie,Handoff> handoffs = new IdentityHashMap<>();
    private final IdentityHashMap<IsoZombie,Motion> observations=new IdentityHashMap<>();
    private ZombieVictimPort victims;
    private List<Victim> targets=List.of();
    private long now, nextTargets;
    private boolean releasing;
    private static final class Handoff {
        final short id;
        final int instance;
        long nextRelay;
        UdpConnection authorizedOwner;
        boolean ownerUpdateAccepted;
        boolean healthCapped;

        Handoff(IsoZombie zombie, long now) {
            id = zombie.onlineId;
            instance = zombie.getID();
            nextRelay = now;
        }

        boolean live(IsoZombie zombie) {
            return zombie.onlineId == id && zombie.getID() == instance
                && !zombie.isDead() && zombie.getHealth() > 0
                && ServerMap.instance.zombieMap.get(id) == zombie;
        }
    }

    private static final class Motion {
        int instance;short id;float x,y,speed;long at,first,last,blockedUntil,nextDiagnostic;
        final ServerZombiePace pace=new ServerZombiePace();
        UdpConnection reportedOwner;
        short reportedTarget=-1;
        long reportedAt;
    }
    private ServerZombieController() { }
    public static ServerZombieController getInstance(){return INSTANCE;}
    public void install(ZombieVictimPort port){victims=java.util.Objects.requireNonNull(port);}
    public boolean controls(IsoZombie zombie){
        var session=sessions.get(zombie);
        return GameServer.server && session!=null && session.nativeBody.onlineId==zombie.onlineId
            && session.nativeBody.instanceId==zombie.getID();
    }
    public boolean acceptsCompanionShove(IsoZombie zombie, IsoPlayer actor) {
        return Thread.currentThread() == GameServer.mainThread && nativeSimulation(zombie)
                && sessions.get(zombie).identity.body() == actor && zombie.getTarget() == actor;
    }

    public boolean nativeSimulation(IsoZombie zombie) {
        if(!NATIVE_SIMULATION || !GameServer.server || zombie.getOwner()!=null)return false;
        var session=sessions.get(zombie);
        return session!=null && session.nativeSimulation && controls(zombie);
    }
    public AnimationVariableSource animationVariables(IsoZombie zombie) {
        return sessions.get(zombie).animationVariables;
    }
    public boolean isEncounterTarget(IsoZombie zombie,Object target) {
        return sessions.get(zombie).identity.body()==target;
    }
    public boolean nativeTargetVisible(IsoZombie zombie) {
        var session=sessions.get(zombie);
        if(zombie.getTarget()!=session.identity.body())return false;
        var victim=victims.resolve(session.identity.id());
        return victim!=null && victim.body()==session.identity.body()
            && session.nativeBody.distance(victim)<=ServerZombieSession.LOCAL_PURSUIT_RANGE && session.nativeBody.visible(victim);
    }

    private static final class NativeCallbacks {
        private static final java.lang.reflect.Method CHARACTER=callback(IsoGameCharacter.class);
        private static final java.lang.reflect.Method ZOMBIE=callback(IsoZombie.class);
        private static final java.lang.reflect.Method ALMOST_UP =
            callback(IsoZombie.class, "OnAnimEvent_IsAlmostUp", IsoGameCharacter.class);
        private static java.lang.reflect.Method callback(Class<?> owner) {
            return callback(owner, "registerVariableCallbacks");
        }
        private static java.lang.reflect.Method callback(Class<?> owner, String name, Class<?>... arguments) {
            try {
                var method=owner.getDeclaredMethod(name, arguments);
                method.setAccessible(true);
                return method;
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Missing native zombie animation callback " + name,failure);
            }
        }
        private static void register(IsoZombie zombie) {
            try {
                CHARACTER.invoke(zombie);
                ZOMBIE.invoke(zombie);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Native zombie animation callback registration failed",failure);
            }
        }
    }
    public void nativeAlmostUp(IsoZombie zombie) {
        // Dedicated zombies omit this listener, which clears the native floor and sitting flags.
        try {
            NativeCallbacks.ALMOST_UP.invoke(zombie, zombie);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Native zombie stand-up callback failed", failure);
        }
    }
    public void scheduleNative(java.util.function.Consumer<IsoZombie> add) {
        if(!NATIVE_SIMULATION)return;
        for(var entry:sessions.entrySet()){
            var zombie=entry.getKey();
            var session=entry.getValue();
            if(nativeSimulation(zombie)&&session.nativeBody.valid()&&victims.resolve(session.identity.id())!=null)add.accept(zombie);
        }
    }
    public void beginNativeAttack(IsoZombie zombie) {
        sessions.get(zombie).committed=false;
    }
    public void nativeAttackContact(IsoZombie zombie,String reaction) {
        var session=sessions.get(zombie);
        session.nativeContact(victims.resolve(session.identity.id()),victims,reaction);
    }
    /** Once per packer auth frame, before per-zombie ownership reassessment. */
    public void beginFrame(){
        now=System.nanoTime();
        if(victims==null || !ENABLED)return;
        cloud.apocalipse.pz.agent.features.npc.pathfind.WalkOnlyMover.updateResults();
        if(now>=nextTargets){targets=List.copyOf(victims.snapshot());nextTargets=now+100_000_000L;}
        for(var entry:new ArrayList<>(sessions.entrySet())){
            var session=entry.getValue();
            String reason=session.nativeSimulation && DebugOptions.instance.threadAnimation.getValue() ? "asynchronous_animation"
                : session.update(victims.resolve(session.identity.id()),victims,now);
            if(reason!=null)release(entry.getKey(),reason,now);
        }
        observations.entrySet().removeIf(e->now-e.getValue().last>10_000_000_000L);
    }
    /** Called inside the existing native ownership traversal; never scans the population again. */
    public boolean retainOrAcquire(IsoZombie zombie){
        var reported=controls(zombie)?null:rememberedOwnerPursuit(zombie,observations.get(zombie),now);
        return acquire(zombie,targets,false,reported,now);
    }
    /** Validated NPC combat intent is direct evidence of mutual hostility. */
    public boolean engage(IsoZombie zombie,short victimId){
        if(!GameServer.server || victims==null)return false;
        var victim=victims.resolve(victimId);
        long stamp=System.nanoTime();
        return victim==null?rejected(zombie,"npc_ineligible",stamp):acquire(zombie,List.of(victim),true,null,stamp);
    }
    private boolean acquire(IsoZombie zombie,List<Victim> candidates,boolean engaged,Victim reported,long stamp){
        if(releasing || !GameServer.server || GameServer.mainThread != Thread.currentThread())return false;
        if(ServerCorpseDragAuthority.controls(zombie))return false;
        // Roaming reassessment defers to an active companion grant. A validated
        // combat encounter may take over after victim and body validation below.
        if(!engaged && reported==null && CompanionZombies.owns(zombie))return false;
        if(controls(zombie)){
            var session=sessions.get(zombie);
            if(engaged && candidates.stream().anyMatch(v->v.body()==session.identity.body()))session.engaged=true;
            return true;
        }
        if(!GameServer.server || !ENABLED || stamp==0 || victims==null || reported==null&&candidates.isEmpty()
            || zombie.isDead() || zombie.onlineId==-1)return false;
        if(reported==null){
            boolean nearby=false;
            for(var candidate:candidates)if(candidate.z()==zombie.getZi()
                && Math.hypot(candidate.x()-zombie.getX(),candidate.y()-zombie.getY())<12){nearby=true;break;}
            if(!nearby)return false;
        }
        if(sessions.size()+handoffs.size()>=MAX_SESSIONS&&!handoffs.containsKey(zombie))
            return rejected(zombie,"session_limit",stamp);
        var motion=observations.get(zombie);
        if(motion!=null && motion.instance==zombie.getID() && motion.id==zombie.onlineId && stamp<motion.blockedUntil)
            return rejected(zombie,"reaction_or_release_cooldown",stamp);
        // Take the best existing sample or native fallback; sampling must not add
        // another delay after the native two-second ownership interval.
        float pace=speed(zombie,motion);
        var adapter=new ServerZombieNativeAdapter(zombie,pace);
        if(!adapter.valid())return rejected(zombie,"invalid_body",stamp);
        if(adapter.needsNativeTraversal())return rejected(zombie,"native_stairs",stamp);
        if(adapter.interrupted(NATIVE_SIMULATION))return rejected(zombie,"native_reaction_or_state",stamp);
        Victim choice=reported;
        boolean ownerPursuit=reported!=null;
        double nearest=12;
        String refusal="no_sight_or_proximity";
        if(!ownerPursuit)for(var candidate:candidates){
            double distance=adapter.distance(candidate);
            if(candidate.z()!=adapter.z() || distance>=nearest)continue;
            if(!engaged && adapter.playerTakesPriority(candidate)){refusal="closer_player";continue;}
            // Close proximity can trigger a native route request even behind furniture.
            // It does not authorize an attack or movement through a blocked segment.
            if(!adapter.visible(candidate) && distance>=6)continue;
            choice=candidate;nearest=distance;
        }
        if(choice==null)return rejected(zombie,refusal,stamp);
        // A verified encounter does not wait for the roaming ownership cooldown.
        boolean immediate=!ownerPursuit&&adapter.immediate(choice);
        if(!engaged && !ownerPursuit && !immediate && zombie.getOwner()!=null && System.currentTimeMillis()-zombie.lastChangeOwner<2000L)
            return rejected(zombie,"owner_cooldown",stamp);
        var current=victims.resolve(choice.id());
        if(current==null || current.body()!=choice.body())return rejected(zombie,"victim_changed",stamp);
        choice=current;
        boolean nativeSimulation=NATIVE_SIMULATION && !DebugOptions.instance.threadAnimation.getValue();
        var session = new ServerZombieSession(adapter,choice,stamp,engaged||ownerPursuit,nativeSimulation,ownerPursuit);
        // The owner thread commits the transfer in order. Invalidate any old
        // companion generation (including an expired one) before native authority.
        CompanionZombies.revokeForTransfer(zombie, "native_npc_encounter");
        var previousHandoff = handoffs.remove(zombie);
        if (previousHandoff != null) logHandoff(zombie, previousHandoff, "reacquired");
        sessions.put(zombie,session);
        NetworkZombieManager.getInstance().moveZombie(zombie,null,null);
        adapter.target(choice);adapter.present(false,false);
        if(nativeSimulation) {
            zombie.setTargetSeenTime(0);
            try {
                NativeCallbacks.register(zombie);
            } catch (RuntimeException | LinkageError failure) {
                release(zombie,"animation_callbacks_unavailable",stamp);
                HumanLog.log(HumanLog.Level.ERROR,()->"Native zombie callbacks unavailable: "+failure.getClass().getSimpleName());
                return false;
            }
        }
        adapter.diagnostic("acquired",(engaged?"npc_combat":ownerPursuit?"owner_reported_npc":immediate?"npc_proximity":"npc_target")+"; target="+choice.id()+"; speed="+pace
            +"; speedSource="+(ServerZombiePace.measured(zombie)?"captured_walk_2"
                :motion!=null && motion.pace.usable(stamp)?"filtered_owner_sample":"native_walk_fallback"));
        return true;
    }
    private Victim rememberedOwnerPursuit(IsoZombie zombie,Motion sample,long stamp){
        if(sample==null||sample.reportedTarget==-1||sample.reportedOwner==null||sample.reportedOwner!=zombie.getOwner()
            ||sample.id!=zombie.onlineId||sample.instance!=zombie.getID()||stamp<sample.reportedAt
            ||stamp-sample.reportedAt>OWNER_PURSUIT_FRESH_NANOS)return null;
        return resolveOwnerPursuit(zombie,sample.reportedTarget);
    }

    private Victim resolveOwnerPursuit(IsoZombie zombie,short targetId){
        if(victims==null||zombie.getOwner()==null||targetId==-1)return null;
        var victim=victims.resolve(targetId);
        return victim!=null&&zombie.getTarget()==victim.body()&&zombie.getZi()==victim.z()?victim:null;
    }

    private boolean rejected(IsoZombie zombie,String reason,long stamp){
        var sample=observations.get(zombie);
        if(sample==null || sample.instance!=zombie.getID() || sample.id!=zombie.onlineId){
            if(sample==null && observations.size()>=MAX_OBSERVATIONS)return false;
            sample=new Motion();sample.instance=zombie.getID();sample.id=zombie.onlineId;
            sample.first=sample.at=stamp;sample.x=zombie.getX();sample.y=zombie.getY();observations.put(zombie,sample);
        }
        sample.last=stamp;
        if(stamp>=sample.nextDiagnostic){
            sample.nextDiagnostic=stamp+2_000_000_000L;
            HumanLog.log(HumanLog.Level.DEBUG,()->"zombie acquisition id="+zombie.onlineId
                +"; instance="+zombie.getID()+"; rejected="+reason+"; state="
                +(zombie.getCurrentState()==null?"null":zombie.getCurrentState().getClass().getSimpleName())
                +"; position="+zombie.getX()+","+zombie.getY());
        }
        return false;
    }
    /**
     * Legacy strikes publish attack animations to clients without entering the native
     * server attack state. Supplement the native count only for those missing windups.
     */
    public boolean legacyDragDown(Victim victim,IsoZombie attacker) {
        var strike=sessions.get(attacker);
        var body=victim.body();
        if(strike==null||strike.nativeSimulation||strike.identity.body()!=body
            ||body.isGodMod()||body.isSitOnGround())return false;
        var lore=SandboxOptions.instance.lore;
        if(!lore.zombiesDragDown.getValue())return false;
        int required=switch(lore.strength.getValue()){case 1->2;case 3->6;default->3;};
        boolean crawlers=lore.zombiesCrawlersDragDown.getValue();
        int count=body.getSurroundingAttackingZombies(crawlers);
        for(var session:sessions.values()){
            var zombie=session.nativeBody.zombie;
            if(session.nativeSimulation||session.phase!=ServerZombieSession.Phase.WINDUP
                ||strike.lastUpdate-session.phaseUntil>ServerZombieSession.STRIKE_GRACE_NANOS
                ||session.identity.body()!=body||zombie.getOwner()!=null||zombie.getTarget()!=body
                ||zombie.isCrawling()&&!crawlers||zombie.DistToSquared(body)>=.80999994F)continue;
            var state=zombie.getCurrentState();
            if(state==AttackState.instance()||state==AttackNetworkState.instance()
                ||state==LungeState.instance()||state==LungeNetworkState.instance())continue;
            if(session.nativeBody.valid()&&session.nativeBody.contact(victim,.9)&&++count>=required)return true;
        }
        return false;
    }

    /** Observe accepted owner packets only; use real positions rather than predicted goals. */
    public void received(IsoZombie zombie,ZombiePacket packet){
        if(!ENABLED||victims==null||controls(zombie))return;
        var handoff = handoffs.get(zombie);
        if (handoff != null && handoff.live(zombie) && handoff.authorizedOwner != null
            && handoff.authorizedOwner == zombie.getOwner()) {
            if (!handoff.ownerUpdateAccepted) {
                handoff.ownerUpdateAccepted = true;
                logHandoff(zombie, handoff, "first_owner_update_accepted");
            }
            if (!handoff.healthCapped) handoffs.remove(zombie);
        }
        boolean nearby=false;
        for(var candidate:targets)if(candidate.z()==packet.realZ
            && Math.hypot(candidate.x()-packet.realX,candidate.y()-packet.realY)<24){nearby=true;break;}
        var reported=resolveOwnerPursuit(zombie,packet.target);
        if(!nearby&&reported==null)return;
        boolean transferable=allowsOwnerTransfer(packet.realState,reported!=null);
        long stamp=System.nanoTime();
        var sample=observations.get(zombie);
        if(sample==null){
            if(observations.size()>=MAX_OBSERVATIONS){
                if(reported!=null&&transferable)acquire(zombie,List.of(),false,reported,stamp);
                return;
            }
            sample=new Motion();sample.id=zombie.onlineId;sample.instance=zombie.getID();sample.x=packet.realX;sample.y=packet.realY;sample.at=sample.first=stamp;
            observations.put(zombie,sample);
        }
        if(sample.id!=zombie.onlineId || sample.instance!=zombie.getID()){
            observations.remove(zombie);received(zombie,packet);return;
        }
        long elapsed=stamp-sample.at;
        if(elapsed>=200_000_000L){
            float measured=(float)(Math.hypot(packet.realX-sample.x,packet.realY-sample.y)/(elapsed/1_000_000_000.0));
            if(elapsed<=1_500_000_000L && measured>=.1F && measured<=4F
                && (packet.realState==ZombieState.WalkToward || packet.realState==ZombieState.PathFind || packet.realState==ZombieState.Lunge
                    || packet.realState==ZombieState.WalkTowardNetwork || packet.realState==ZombieState.LungeNetwork)){
                sample.pace.sample(measured,ServerZombiePace.nativeSpeed(zombie),stamp);
                sample.speed=sample.pace.usable(stamp)?measured:0;
            }
            sample.x=packet.realX;sample.y=packet.realY;sample.at=stamp;
        }
        sample.last=stamp;
        sample.reportedOwner=zombie.getOwner();
        sample.reportedTarget=packet.target;
        sample.reportedAt=stamp;
        // Reactions stay with the current simulator. A client attack can be
        // replaced by a server-owned attack after server contact validation.
        if(!transferable)sample.blockedUntil=Math.max(sample.blockedUntil,stamp+750_000_000L);
        else if(reported!=null)acquire(zombie,List.of(),false,reported,stamp);
    }

    static boolean allowsOwnerTransfer(ZombieState state,boolean reportedNpc){
        return switch(state){
            case Idle,TurnAlerted,FaceTarget,WalkToward,WalkTowardNetwork,Lunge,LungeNetwork,PathFind->true;
            case Attack,AttackNetwork->reportedNpc;
            default->false;
        };
    }
    private float speed(IsoZombie zombie,Motion sample){
        if(sample!=null && sample.instance==zombie.getID() && sample.id==zombie.onlineId)return sample.pace.speed(zombie,System.nanoTime());
        return ServerZombiePace.nativeSpeed(zombie);
    }
    /** Native weapon damage owns reactions; suppress the current attack without reassigning a native encounter. */
    public void hit(IsoZombie zombie) {
        if (!controls(zombie)) return;
        long stamp = System.nanoTime();
        var session = sessions.get(zombie);
        if (session.nativeSimulation) session.weaponHit(stamp);
        else release(zombie, "weapon_hit", stamp);
    }
    private void release(IsoZombie zombie,String reason,long stamp){
        var session=sessions.remove(zombie);if(session==null)return;
        session.nativeBody.close();
        session.nativeBody.diagnostic("released", reason + "; currentId=" + zombie.onlineId
            + "; state=" + (zombie.getCurrentState() == null ? "none" : zombie.getCurrentState().getClass().getSimpleName())
            + "; registered=" + (ServerMap.instance.zombieMap.get(session.nativeBody.onlineId) == zombie)
            + "; square=" + (zombie.getCurrentSquare() != null) + "; dead=" + zombie.isDead()
            + "; health=" + zombie.getHealth());
        if(zombie.getID()!=session.nativeBody.instanceId || zombie.onlineId!=session.nativeBody.onlineId)return;
        var sample=observations.get(zombie);
        if(sample==null && observations.size()<MAX_OBSERVATIONS){sample=new Motion();sample.instance=zombie.getID();sample.id=zombie.onlineId;observations.put(zombie,sample);}
        if(sample!=null){sample.blockedUntil=stamp+2_000_000_000L;sample.last=stamp;}
        if(!reason.equals("native_stairs") && zombie.target==session.identity.body())zombie.setTarget(null);
        if(session.nativeSimulation) {
            zombie.getPathFindBehavior2().cancel();
            zombie.setPath2(null);
            zombie.setMoving(false);
            if(zombie.hasAnimationPlayer())zombie.getAnimationPlayer().resetDeferredMovementAccum();
        }
        zombie.getNetworkCharacterAI().resetSpeedLimiter();
        zombie.lastChangeOwner=0; // A release must not wait for the ordinary transfer cooldown.
        if(ServerMap.instance.zombieMap.get(zombie.onlineId)==zombie){
            if (!reason.equals("shutdown")) {
                var handoff = new Handoff(zombie, stamp);
                if (handoff.live(zombie)) {
                    handoffs.put(zombie, handoff);
                    logHandoff(zombie, handoff, "waiting_for_owner");
                }
            }
            releasing=true;
            try{NetworkZombieManager.getInstance().updateAuth(zombie);}
            finally{releasing=false;}
        }
    }
    public void prepare(IsoZombie zombie,ZombiePacket packet){
        if(controls(zombie)&&!nativeSimulation(zombie))sessions.get(zombie).nativeBody.packet(packet);
    }
    public boolean relayingHandoff(IsoZombie zombie) {
        var handoff = handoffs.get(zombie);
        return handoff != null && !handoff.ownerUpdateAccepted && handoff.live(zombie);
    }

    public void protectHandoffHealth(IsoZombie zombie, ZombiePacket packet) {
        var handoff = handoffs.get(zombie);
        if (handoff == null || !handoff.live(zombie)) return;
        int serverHealth = Math.round(zombie.getHealth() * 1000F);
        short reported = packet.health;
        boolean stale = reported > serverHealth;
        if (stale) {
            packet.health = (short) serverHealth;
            if (!handoff.healthCapped) {
                HumanLog.log(HumanLog.Level.DEBUG, () -> "zombie handoff id=" + zombie.onlineId
                    + "; phase=owner_health_capped; reported=" + reported / 1000F + "; server=" + zombie.getHealth());
            }
        }
        handoff.healthCapped = stale;
    }

    public void ownerChanged(IsoZombie zombie) {
        var handoff = handoffs.get(zombie);
        if (handoff == null) return;
        handoff.authorizedOwner = null;
        handoff.ownerUpdateAccepted = false;
        handoff.nextRelay = 0;
        logHandoff(zombie, handoff, zombie.getOwner() == null ? "waiting_for_owner" : "vanilla_owner_assigned");
    }

    public void authorizationSubmitted(UdpConnection owner, java.util.List<Short> ids) {
        if (handoffs.isEmpty()) return;
        for (short id : ids) {
            var zombie = ServerMap.instance.zombieMap.get(id);
            var handoff = handoffs.get(zombie);
            if (handoff != null && handoff.live(zombie) && zombie.getOwner() == owner
                && handoff.authorizedOwner != owner) {
                handoff.authorizedOwner = owner;
                logHandoff(zombie, handoff, "authorization_submitted");
            }
        }
    }

    public void addRelays(java.util.Collection<IsoZombie> output){
        for(var entry:sessions.entrySet())if(controls(entry.getKey()) && entry.getValue().relayDue(now))output.add(entry.getKey());

        // Keep live subjects visible until the currently authorized owner sends
        // an update that the original server accepts.
        var iterator = handoffs.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            var zombie = entry.getKey();
            var handoff = entry.getValue();
            if (!handoff.live(zombie)) {
                iterator.remove();
                logHandoff(zombie, handoff, "body_removed_or_dead");
            } else if (!handoff.ownerUpdateAccepted && now >= handoff.nextRelay) {
                output.add(zombie);
                handoff.nextRelay = now + HANDOFF_RELAY_NANOS;
            }
        }
    }

    private static void logHandoff(IsoZombie zombie, Handoff handoff, String phase) {
        ZombieHandoffTrace.server(zombie, phase);
        HumanLog.log(HumanLog.Level.DEBUG, () -> "zombie handoff id=" + handoff.id
            + "; instance=" + handoff.instance + "; phase=" + phase + "; currentId=" + zombie.onlineId
            + "; registered=" + (ServerMap.instance.zombieMap.get(handoff.id) == zombie)
            + "; square=" + (zombie.getCurrentSquare() != null) + "; dead=" + zombie.isDead()
            + "; health=" + zombie.getHealth());
    }
    public void reset(){
        for(var zombie:new ArrayList<>(sessions.keySet()))release(zombie,"shutdown",System.nanoTime());
        handoffs.clear();observations.clear();targets=List.of();nextTargets=0;victims=null;
    }
}
