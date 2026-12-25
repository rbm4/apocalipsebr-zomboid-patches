package cloud.apocalipse.pz.agent.features.npc;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanActivityController;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanProfile;
import zombie.characters.CheatType;
import zombie.characters.IsoPlayer;
import zombie.characters.SurvivorDesc;
import zombie.core.raknet.UdpConnection;
import zombie.iso.IsoCell;

/** A server-owned presentation actor, deliberately outside live-player simulation. */
final class ServerHuman {
    private final Thread authority = Thread.currentThread();
    void requireAuthority() {
        if(Thread.currentThread()!=authority)throw new IllegalStateException("NPC native capability requires server owner");
    }
    final ServerHumanDefinition definition;
    final String incarnation = java.util.UUID.randomUUID().toString();
    final IsoPlayer player;
    final boolean playerAccount;
    final boolean runsServerNpcRules;
    boolean trackedPlayerAccount;
    final Set<UdpConnection> viewers = Collections.newSetFromMap(new IdentityHashMap<>());
    final java.util.Map<UdpConnection, ServerHumanTransport.MovementPresentation> movementPresentation = new IdentityHashMap<>();
    final ServerHumanMovementVariables movementVariables = new ServerHumanMovementVariables();
    final HumanActivityController activity;
    final HumanProfile profile;
    final ServerHumanActuator actuator;
    final ServerHumanMovement movement;
    final ServerHumanWalking walking;
    final ServerHumanPerception perception;
    final ServerHumanTerritory territory;
    final ServerHumanCombat combat;
    final ServerHumanInventory inventory;
    final ServerHumanLight light;
    final ServerHumanSpeech speech;
    ServerHumanPlanning planning;
    private ServerHumanFurniture furnitureOwner;
    private ServerHumanFurniture.Observer furniture;
    ServerHumanSeating seating;
    cloud.apocalipse.pz.agent.features.npc.seating.HumanSeating seatingPort(){
        requireAuthority();if(furnitureOwner==null)return cloud.apocalipse.pz.agent.features.npc.seating.HumanSeating.UNSUPPORTED;
        if(seating==null)seating=new ServerHumanSeating(this,furnitureOwner);return seating;
    }
    void restoreSeatingPosition(){
        seatingPort();
        seating.restorePosition();
    }
    boolean motionAllowed(){requireAuthority();return player.getVehicle()==null && (seating==null||seating.readyForMotion());}
    void attachFurniture(ServerHumanFurniture service){
        requireAuthority();if(furnitureOwner!=null)throw new IllegalStateException("Furniture already bound");
        furniture=service.register(this);furnitureOwner=service;
    }
    cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Frame furnitureSnapshot(){
        requireAuthority();return furniture==null?cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Frame.EMPTY:furniture.snapshot();
    }
    void attachPlanning(cloud.apocalipse.pz.agent.features.npc.planning.NpcDecisionPlanner planner) {
        if(planning!=null)throw new IllegalStateException("Planning already bound");
        planning=new ServerHumanPlanning(planner);
        if(activity.behavior() instanceof cloud.apocalipse.pz.agent.features.npc.brain.HumanModuleRuntime runtime){
            var engagement=runtime.module(cloud.apocalipse.pz.agent.features.npc.brain.EngageZombiesModule.class);
            if(engagement!=null)engagement.bindPlanning(planning);
        }
    }
    boolean aiming;
    boolean companionReloadPresentation;
    final ZombieBiteGuard biteGuard=new ZombieBiteGuard();
    final ServerHumanBiteReaction biteReaction=new ServerHumanBiteReaction();
    final ServerHumanAttackReplay playerAttackReplay = new ServerHumanAttackReplay();
    long nextPlayerHitTrace;
    int playerHitTraceLines;
    final java.util.Map<UdpConnection,ServerHumanTransport.Equipment> equipmentPresentation=new IdentityHashMap<>();
    final cloud.apocalipse.pz.agent.features.npc.state.HumanStateStore state;
    final ServerHumanPhysiology physiology;
    final ServerHumanHealing healing;
    ServerHumanSquadAssist squadAssist;
    float postX, postY, postZ;
    void rememberPost() {
        postX = player.getX();
        postY = player.getY();
        postZ = player.getZ();
    }
    String emote;
    private boolean disposed;
    private boolean activitiesStopped;
    cloud.apocalipse.pz.agent.features.npc.encounters.HumanRelationships.Key deathKiller;

    ServerHuman(ServerHumanDefinition definition, short onlineId, IsoCell cell) {
        this(definition,onlineId,cell,new cloud.apocalipse.pz.agent.features.npc.state.HumanStateStore(cloud.apocalipse.pz.agent.features.npc.state.HumanState.INITIAL));
    }

    ServerHuman(ServerHumanDefinition definition, short onlineId, IsoCell cell, cloud.apocalipse.pz.agent.features.npc.state.HumanStateStore state) {
        this(definition, onlineId, cell, state, new cloud.apocalipse.pz.agent.features.npc.traversal.TraversalWorld());
    }

    ServerHuman(ServerHumanDefinition definition, short onlineId, IsoCell cell, cloud.apocalipse.pz.agent.features.npc.state.HumanStateStore state,
                cloud.apocalipse.pz.agent.features.npc.traversal.TraversalWorld traversalWorld) {
        this(definition, onlineId, cell, state, traversalWorld, null, false, false);
    }

    ServerHuman(ServerHumanDefinition definition, short onlineId, IsoCell cell,
                cloud.apocalipse.pz.agent.features.npc.state.HumanStateStore state,
                cloud.apocalipse.pz.agent.features.npc.traversal.TraversalWorld traversalWorld,
                IsoPlayer restored, boolean playerAccount, boolean alifeControlled) {
        this.state=state;
        this.playerAccount = playerAccount;
        this.runsServerNpcRules = !playerAccount && !alifeControlled;
        this.definition = definition;
        this.profile = ServerHumanProfiles.registry().require(definition.profileId());
        this.activity = new HumanActivityController(ServerHumanProfiles.registry().create(profile),profile.dialogue(),profile.trading());
        this.player = restored == null ? createPlayer(definition, cell) : restored;
        try {
        initializePlayer(definition, onlineId, cell, restored != null);
        this.movement = new ServerHumanMovement(this, traversalWorld);
        this.walking = new ServerHumanWalking(this);
        this.territory = new ServerHumanTerritory(this);
        this.perception = new ServerHumanPerception(this);
        this.inventory = new ServerHumanInventory(this);
        this.combat = new ServerHumanCombat(this);
        this.actuator = new ServerHumanActuator(this);
        this.physiology = new ServerHumanPhysiology(this);
        var medical=profile.modules().stream().filter(b->b.moduleId().equals("healing")).findFirst().orElse(null);
        this.healing=medical==null?null:new ServerHumanHealing(this,cloud.apocalipse.pz.agent.features.npc.healing.HealingSettings.from(medical.parameters()));
        if(healing!=null&&activity.behavior() instanceof cloud.apocalipse.pz.agent.features.npc.brain.HumanModuleRuntime runtime){
            runtime.module(cloud.apocalipse.pz.agent.features.npc.healing.HealingModule.class).bind(healing);
            var survival=runtime.module(cloud.apocalipse.pz.agent.features.npc.survival.SurvivalModule.class);
            if(survival!=null)survival.bindHealing(healing,healing.settings);
        }
        this.speech = new ServerHumanSpeech(this);
        ServerHumanEncounters.bind(this);
        ServerHumanRetaliation.bind(this);
        // Native Safety starts enabled. A combatant must advertise safety off to
        // stock clients, or two safety-on actors are filtered before any hit packet.
        if(ServerHumanRetaliation.module(this)!=null)this.player.getSafety().setEnabled(false);
        this.light = playerAccount ? null : ServerHumanLight.mount(player);
        } catch(RuntimeException|LinkageError failure){
            cleanupPartial(failure);
            throw failure;
        }
    }

    private static IsoPlayer createPlayer(ServerHumanDefinition definition, IsoCell cell) {
        var descriptor = new SurvivorDesc(false);
        descriptor.setFemale(definition.female());
        descriptor.setForename(definition.displayName());
        descriptor.setSurname("");
        descriptor.getHumanVisual().setSkinTextureIndex(0);
        descriptor.getHumanVisual().setHairModel(definition.female() ? "Bob" : "Short");
        descriptor.getHumanVisual().setBeardModel("");
        descriptor.dressInNamedOutfit(definition.outfit());

        // Zero coordinates avoid IsoGameCharacter's automatic addMovingObject path.
        return new IsoPlayer(cell, descriptor, 0, 0, 0);
    }

    private void initializePlayer(ServerHumanDefinition definition, short onlineId, IsoCell cell, boolean restored) {
        // Also detach additions made by constructor callbacks. No server chunks are pinned.
        cell.getAddList().remove(this.player);
        cell.getObjectList().remove(this.player);
        this.player.removeFromSquare();
        this.player.remote = true;
        this.player.playerIndex = -1;
        this.player.setOnlineID(onlineId);
        // Stock overhead rendering resets displayName and rebuilds it from username.
        // The factory reserves this presentation name for the lifetime of the process.
        this.player.setUsername(definition.displayName());
        this.player.setDisplayName(definition.displayName());
        // The server initializes this actor's flags without a player's self-toggle permissions.
        if (!playerAccount && !this.player.isDead()) this.player.getCheats().set(CheatType.GOD_MODE, profile.cheats().godMode());
        // Native ghost mode aliases invisibility in 42.22.2 and would hide the
        // actor from ordinary clients. Zombie immunity is owned independently
        // by ServerHumanZombieVictims using the profile's ghostMode flag.
        if (!playerAccount) this.player.getCheats().set(CheatType.INVISIBLE, profile.cheats().invisible());
        this.player.setX(definition.x());
        this.player.setY(definition.y());
        this.player.setZ(definition.z());
        this.player.realx = definition.x();
        this.player.realy = definition.y();
        this.player.realz = (byte)definition.z();
        if (!restored) this.player.setForwardIsoDirection(definition.facing());
        this.player.setVariable("IdleSpeed", 1.0F);
        rememberPost();
    }

    /** Native construction succeeded but an adapter rejected initialization: release every acquired capability. */
    private void cleanupPartial(Throwable failure){
        if(healing!=null)attempt(failure,healing::close);
        if(speech!=null)attempt(failure,speech::cancel);
        if(combat!=null)attempt(failure,combat::stop);
        if(movement!=null)attempt(failure,movement::close);
        attempt(failure,()->player.getCell().getAddList().remove(player));
        attempt(failure,()->player.getCell().getObjectList().remove(player));
        attempt(failure,player::removeFromSquare);
        attempt(failure,()->player.getDescriptor().setInstance(null));
        attempt(failure,()->player.getEmitter().stopAll());
    }
    private static void attempt(Throwable original,Runnable cleanup){try{cleanup.run();}catch(RuntimeException|LinkageError failure){original.addSuppressed(failure);}}

    boolean isRelevant(UdpConnection connection) {
        return connection.isFullyConnected() && connection.isRelevantTo(player.getX(), player.getY());
    }

    void stopActivities() {
        requireAuthority();
        if(activitiesStopped)return;activitiesStopped=true;
        try {
        var vehicle = player.getVehicle();
        if (vehicle != null) vehicle.exitRSync(player);
        if(seating!=null)seating.close();
        speech.cancel();
        if(healing!=null)healing.close();
        activity.stop(System.nanoTime(), actuator);
        combat.stop();
        actuator.closeCorpses();
        ServerHumanDialogue.close(this, "removed");
        ServerHumanTrading.close(this);
        movement.close();
        perception.clear();
        } finally {
            try{if(furnitureOwner!=null){furnitureOwner.remove(this);furnitureOwner=null;furniture=null;}}
            finally{
                try{if(planning!=null)planning.close();}
                finally{if(light!=null)light.close();}
            }
        }
    }
    void dispose() {
        if (disposed) return;
        disposed = true;
        try {
            if (trackedPlayerAccount) {
                cloud.apocalipse.pz.agent.features.postgres.player.PlayerRuntime.closeCompanion(player);
                trackedPlayerAccount = false;
            }
        } finally {
            disposePresentation();
        }
    }

    private void disposePresentation() {
        stopActivities();
        // Never call normal disconnectPlayer(): this actor has no account/connection/save.
        for (UdpConnection connection : viewers) {
            if (connection.isFullyConnected()) ServerHumanTransport.remove(this, connection);
        }
        viewers.clear();
        movementPresentation.clear();
        equipmentPresentation.clear();
        if (playerAccount) zombie.iso.IsoWorld.instance.survivorDescriptors.remove(player.getDescriptor().getID(), player.getDescriptor());
        player.getDescriptor().setInstance(null);
        player.getCell().getAddList().remove(player);
        player.getCell().getObjectList().remove(player);
        player.removeFromSquare();
        player.getEmitter().stopAll();
    }
}
