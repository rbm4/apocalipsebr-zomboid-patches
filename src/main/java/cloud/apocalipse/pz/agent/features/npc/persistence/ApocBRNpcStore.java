package cloud.apocalipse.pz.agent.features.npc.persistence;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.postgres.PostgresRuntime;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import cloud.apocalipse.pz.agent.features.npc.*;
import cloud.apocalipse.pz.agent.features.npc.profiles.*;
import cloud.apocalipse.pz.agent.features.npc.state.HumanState;
import zombie.iso.IsoDirections;
import zombie.debug.DebugLog;

/** Detached NPC persistence boundary. The worker never reads/mutates a live game object. */
public final class ApocBRNpcStore {
    public record State(ServerHumanDefinition definition,HumanLifecycle.State lifecycle,int activations,
                        int profileRevision,float x,float y,int z,long revision,boolean retired,HumanState physiology,
                        cloud.apocalipse.pz.agent.features.npc.death.HumanDeathState death) {
        public State(ServerHumanDefinition d,HumanLifecycle.State life,int activations,int profile,float x,float y,int z,long revision,boolean retired,HumanState physiology){
            this(d,life,activations,profile,x,y,z,revision,retired,physiology,cloud.apocalipse.pz.agent.features.npc.death.HumanDeathState.NONE);
        }
        public State(ServerHumanDefinition d,HumanLifecycle.State life,int activations,int profile,float x,float y,int z,long revision,boolean retired){
            this(d,life,activations,profile,x,y,z,revision,retired,life==HumanLifecycle.State.DEAD
                ?cloud.apocalipse.pz.agent.features.npc.state.HumanStateReducer.reduce(HumanState.INITIAL,new cloud.apocalipse.pz.agent.features.npc.state.HumanMutation.Kill()):HumanState.INITIAL);
        }
        public State {
            Objects.requireNonNull(definition);Objects.requireNonNull(lifecycle);Objects.requireNonNull(physiology);Objects.requireNonNull(death);
            if(activations<0||profileRevision<0||revision<1||!Float.isFinite(x)||!Float.isFinite(y)||x<0||y<0||x>=Integer.MAX_VALUE||y>=Integer.MAX_VALUE||z< -32||z>31)
                throw new IllegalArgumentException("Invalid NPC snapshot");
        }
    }
    public record Restored(State state,boolean activate) { }
    public record DialogueIdentity(String npc,String dialogue,String kind,String account) {
        public DialogueIdentity {
            if(npc==null||npc.isBlank()||npc.length()>128||dialogue==null||!dialogue.matches("[A-Za-z0-9_.-]{1,128}")
                ||!("steam".equals(kind)||"username".equals(kind))||account==null||account.isBlank()||account.length()>128)
                throw new IllegalArgumentException("Invalid dialogue identity");
        }
    }
    private record EarnedFlag(DialogueIdentity identity,String flag) { }
    public record Loaded(List<HumanProfile> profiles,List<Restored> instances) {
        public Loaded {profiles=List.copyOf(profiles);instances=List.copyOf(instances);}
    }
    private static volatile ApocBRNpcStore instance;
    private final String server,world;
    private final ServerHumanDefinition bootstrap;
    private final ConcurrentHashMap<String,State> pending=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<DialogueIdentity,Set<String>> dialogueFlags=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<EarnedFlag,Boolean> pendingFlags=new ConcurrentHashMap<>();
    private final cloud.apocalipse.pz.agent.features.npc.encounters.HumanRelationships relationships=new cloud.apocalipse.pz.agent.features.npc.encounters.HumanRelationships();
    public cloud.apocalipse.pz.agent.features.npc.encounters.HumanRelationships relationships(){return relationships;}
    private final cloud.apocalipse.pz.agent.features.npc.speech.HumanSpeechMemory speechMemory=new cloud.apocalipse.pz.agent.features.npc.speech.HumanSpeechMemory();
    public cloud.apocalipse.pz.agent.features.npc.speech.HumanSpeechMemory speechMemory(){return speechMemory;}
    private int flagCount;
    private final AtomicReference<Loaded> loaded=new AtomicReference<>();
    private final AtomicReference<List<HumanProfile>> profiles=new AtomicReference<>();
    private final Thread worker;
    private volatile boolean stopping;
    private volatile boolean healthy;
    private Connection connection;
    private long epoch;
    private volatile boolean initialized;
    private String lastIssue="";
    public static boolean enabled(){
        return AgentConfiguration.booleanProperty(AgentConfiguration.NPC_ARG_APOCBR_NPC_PERSISTENCE_ENABLED)
            && AgentConfiguration.postgresSettings().enabled();
    }
    public static ApocBRNpcStore current(){return instance;}
    public Set<String> dialogueFlags(DialogueIdentity identity){return dialogueFlags.getOrDefault(identity,Set.of());}
    /** Capture detached facts only; JDBC and journal writes remain on the worker. */
    public synchronized boolean remember(DialogueIdentity identity,String flag) {
        if(!initialized||!healthy||stopping||flag==null||!flag.matches("[A-Za-z0-9_]{1,48}"))return false;
        var previous=dialogueFlags(identity);if(previous.contains(flag))return true;
        if(previous.size()>=128||flagCount>=100000)return false;
        var next=new HashSet<>(previous);next.add(flag);
        pendingFlags.put(new EarnedFlag(identity,flag),true);
        dialogueFlags.put(identity,Set.copyOf(next));flagCount++;return true;
    }
    public static synchronized ApocBRNpcStore start(String server,String world,ServerHumanDefinition bootstrap) {
        if(!enabled()||!cloud.apocalipse.pz.agent.features.postgres.NpcPersistence.enabled())throw new IllegalStateException("NPC persistence requires the PostgreSQL journal");
        if(instance!=null&&(!instance.server.equals(server)||!instance.world.equals(world)))throw new IllegalStateException("NPC store already owns a different scope");
        if(instance==null)instance=new ApocBRNpcStore(server,world,bootstrap);
        return instance;
    }
    private ApocBRNpcStore(String server,String world,ServerHumanDefinition bootstrap) {
        if(server==null||server.isBlank()||server.length()>128||world==null||world.isBlank()||world.length()>128)throw new IllegalArgumentException("Invalid NPC scope");
        this.server=server;this.world=world;this.bootstrap=bootstrap;
        worker=new Thread(this::run,"ApocBR-NPC-Store");worker.setDaemon(true);worker.start();
    }
    public Loaded takeLoaded(){return loaded.getAndSet(null);}
    public List<HumanProfile> takeProfiles(){return profiles.getAndSet(null);}
    public boolean healthy(){return healthy;}
    public void offer(State state) {
        if(stopping)throw new IllegalStateException("NPC persistence is stopping");
        if(!pending.containsKey(state.definition().key())&&pending.size()>=256)throw new IllegalStateException("NPC checkpoint capacity exceeded");
        pending.compute(state.definition().key(),(key,old)->old==null||old.revision()<state.revision()?state:old);
    }
    private void run() {
        cloud.apocalipse.pz.agent.features.npc.persistence.NpcDatabase.background(()->{
            long nextProfiles=0;
            while(!stopping) {
                try {
                    if(!cloud.apocalipse.pz.agent.features.postgres.NpcPersistence.reachable()) {healthy=false;Thread.sleep(1000);continue;}
                    if(connection==null)connect();
                    if(!initialized) {
                        var definitions=readInstances();var configuration=readProfiles(connection);
                        var dialogues=ApocBRNpcDialogues.read(connection);
                        var labels=ApocBRNpcDialogues.labels(connection);
                        readDialogueFlags();
                        relationships.restore(ApocBRNpcRelationships.read(connection,server,world));
                        var speeches=ApocBRNpcSpeech.catalog(connection);
                        speechMemory.restore(ApocBRNpcSpeech.read(connection,server,world));
                        connection.commit();cloud.apocalipse.pz.agent.features.npc.dialogue.HumanDialogueCatalog.publish(dialogues,labels);
                        cloud.apocalipse.pz.agent.features.npc.speech.HumanSpeechCatalog.publish(speeches);
                        loaded.set(new Loaded(configuration,definitions));initialized=true;nextProfiles=System.nanoTime()+30000000000L;
                    }
                    // Session lock + epoch fence prevent two processes writing the same NPC scope.
                    verifyEpoch(connection,server,world,epoch);
                    connection.commit();
                    flush();
                    if(!lastIssue.isEmpty())DebugLog.log("[ApocBR][NPCStore] connection restored; scope ownership verified");
                    healthy=true;
                    if(System.nanoTime()>=nextProfiles){
                        var configuration=readProfiles(connection);var dialogues=ApocBRNpcDialogues.read(connection);
                        var labels=ApocBRNpcDialogues.labels(connection);
                        connection.commit();cloud.apocalipse.pz.agent.features.npc.dialogue.HumanDialogueCatalog.publish(dialogues,labels);
                        profiles.set(configuration);nextProfiles=System.nanoTime()+30000000000L;
                    }
                    lastIssue="";Thread.sleep(1000);
                } catch(InterruptedException interrupted){if(!stopping)Thread.currentThread().interrupt();break;}
                catch(SQLException|RuntimeException failure) {
                    healthy=false;
                    String issue=switch(failure){
                        case ScopeOwnershipLost lost -> "SQLSTATE=55000; scope epoch changed or is missing; reload required";
                        case ScopeLockBusy busy -> "SQLSTATE=55P03; scope lock still held; retrying";
                        case SQLException sql -> "SQLSTATE="+sql.getSQLState();
                        default -> failure.getClass().getSimpleName();
                    };
                    if(!issue.equals(lastIssue)){DebugLog.log("[ApocBR][NPCStore] worker unavailable "+issue);lastIssue=issue;}
                    closeConnection();
                    if(failure instanceof ScopeOwnershipLost)break;
                    try{Thread.sleep(5000);}catch(InterruptedException interrupted){break;}
                }
            }
            healthy=false;
            // Even after lease loss, journal only old-epoch snapshots; the SQL fence makes them harmless.
            if(initialized)try{flush();}catch(RuntimeException failure){DebugLog.log("[ApocBR][NPCStore] final checkpoint not staged: "+failure.getClass().getSimpleName());}
            closeConnection();
        });
    }
    private void connect()throws SQLException {
        connection=PostgresRuntime.openNpcScopeSession();
        configureScopeTimeouts(connection);
        boolean acquired=tryScopeLock(connection,server,world);
        confirmScope(connection,server,world,acquired,initialized?epoch:null);
        if(!initialized) {
            try(var s=statement(connection,"INSERT INTO npc_engine.scope(server_key,world,epoch) VALUES(?,?,1) ON CONFLICT(server_key,world) DO UPDATE SET epoch=npc_engine.scope.epoch+1 RETURNING epoch",server,world);var r=s.executeQuery()){r.next();epoch=r.getLong(1);}
            materializeServerSpawns(connection,server,world);
            if(bootstrap!=null)insertDefinition(connection,server,world,bootstrap,true);
        }
        connection.commit();
    }
    static void configureScopeTimeouts(Connection connection) throws SQLException {
        // The worker normally checks the epoch every second. If a network drop
        // hides the disconnect from PostgreSQL, let the backend release the lock itself.
        try (var settings=statement(connection, """
            SELECT set_config('idle_session_timeout', '15s', false),
                   set_config('idle_in_transaction_session_timeout', '15s', false)
            """)) {
            settings.execute();
        }
        // Make both settings effective before a lock can be acquired.
        connection.commit();
    }

    static boolean tryScopeLock(Connection connection,String server,String world)throws SQLException {
        try(var s=statement(connection,"SELECT pg_try_advisory_lock(hashtext(?),hashtext(?))","npc-engine:"+server,world);var r=s.executeQuery()){
            if(!r.next())throw new SQLException("NPC scope lock returned no result","08006");
            return r.getBoolean(1);
        }
    }

    static void confirmScope(Connection connection,String server,String world,boolean lockAcquired,Long expectedEpoch)throws SQLException {
        // A session advisory lock survives commit. Read the fence from a new snapshot
        // so a preceding owner can never be missed by the lock query's snapshot.
        connection.commit();
        if(expectedEpoch!=null)verifyEpoch(connection,server,world,expectedEpoch);
        if(!lockAcquired)throw new ScopeLockBusy();
    }

    private static void verifyEpoch(Connection connection,String server,String world,long expected)throws SQLException {
        try(var s=statement(connection,"SELECT epoch FROM npc_engine.scope WHERE server_key=? AND world=?",server,world);var r=s.executeQuery()){
            if(!r.next()||r.getLong(1)!=expected)throw new ScopeOwnershipLost();
        }
    }

    private static final class ScopeLockBusy extends SQLException {
        ScopeLockBusy(){super("NPC scope lock still held","55P03");}
    }

    static final class ScopeOwnershipLost extends SQLException {
        ScopeOwnershipLost(){super("NPC scope epoch changed or is missing","55000");}
    }

    private void closeConnection() {
        var session=connection;
        connection=null;
        // A physical close releases session locks and rolls back open transactions.
        if(session!=null)try{session.close();}catch(SQLException ignored){}
    }
    private void flush() {
        ApocBRNpcSpeech.flush(speechMemory,server,world,epoch);
        ApocBRNpcRelationships.flush(relationships,server,world,epoch);
        for(var flag:pendingFlags.keySet()) {
            var id=flag.identity();
            var sql=new cloud.apocalipse.pz.agent.features.postgres.PersistenceOperations.Sql("""
                INSERT INTO npc_engine.dialogue_flag(server_key,world,npc_key,dialogue_id,identity_kind,player_identity,flag)
                SELECT ?,?,?,?,?,?,? WHERE EXISTS(SELECT 1 FROM npc_engine.scope WHERE server_key=? AND world=? AND epoch=? FOR SHARE)
                ON CONFLICT DO NOTHING
                """,List.of(server,world,id.npc(),id.dialogue(),id.kind(),id.account(),flag.flag(),server,world,epoch));
            cloud.apocalipse.pz.agent.features.postgres.NpcPersistence.submit(new cloud.apocalipse.pz.agent.features.postgres.PersistenceOperations.Account(List.of(sql)));
            pendingFlags.remove(flag);
        }
        for(var entry:pending.entrySet()) {
            State state=entry.getValue();
            cloud.apocalipse.pz.agent.features.postgres.NpcPersistence.submit(new cloud.apocalipse.pz.agent.features.postgres.PersistenceOperations.Account(statements(server,world,epoch,state)));
            pending.remove(entry.getKey(),state);
        }
    }
    private void readDialogueFlags()throws SQLException {
        Map<DialogueIdentity,Set<String>> loadedFlags=new HashMap<>();int count=0;
        try(var s=statement(connection,"SELECT npc_key,dialogue_id,identity_kind,player_identity,flag FROM npc_engine.dialogue_flag WHERE server_key=? AND world=? LIMIT 100001",server,world);var r=s.executeQuery()) {
            while(r.next()) {
                if(++count>100000)throw new SQLException("Dialogue flag cache capacity exceeded","22023");
                var id=new DialogueIdentity(r.getString(1),r.getString(2),r.getString(3),r.getString(4));
                var flags=loadedFlags.computeIfAbsent(id,key->new HashSet<>());flags.add(r.getString(5));
                if(flags.size()>128)throw new SQLException("Account dialogue flag capacity exceeded","22023");
            }
        }
        dialogueFlags.clear();loadedFlags.forEach((id,flags)->dialogueFlags.put(id,Set.copyOf(flags)));flagCount=count;
    }
    static List<cloud.apocalipse.pz.agent.features.postgres.PersistenceOperations.Sql> statements(String server,String world,long epoch,State state) {
        var d=state.definition();
        var definition=new cloud.apocalipse.pz.agent.features.postgres.PersistenceOperations.Sql("""
            INSERT INTO npc_engine.instance(server_key,world,npc_key,username,display_name,profile_id,home_x,home_y,home_z,facing,female,outfit,desired_active,respawn_profile_id,loot_table_id)
            SELECT ?,?,?,?,?,?,?,?,?,?,?,?,?,?,? WHERE EXISTS(SELECT 1 FROM npc_engine.scope WHERE server_key=? AND world=? AND epoch=? FOR SHARE)
            ON CONFLICT(server_key,world,npc_key) DO NOTHING
            """,List.of(server,world,d.key(),d.username(),d.displayName(),d.profileId(),d.x(),d.y(),d.z(),d.facing().name(),d.female(),d.outfit(),state.lifecycle()==HumanLifecycle.State.ACTIVE||state.lifecycle()==HumanLifecycle.State.DEAD,d.deathPolicy().respawnProfile(),d.deathPolicy().loot().id(),server,world,epoch));
        var p=state.physiology();var v=p.vitals();var i=p.injuries();
        var snapshot=new cloud.apocalipse.pz.agent.features.postgres.PersistenceOperations.Sql("""
            INSERT INTO npc_engine.runtime_state(server_key,world,npc_key,epoch,mutation_revision,lifecycle,activations,profile_revision,x,y,z,retired,
                physical_version,state_revision,body_health,body_endurance,need_hunger,need_thirst,need_fatigue,need_pain,need_cold,need_fear,need_sickness,need_dirtiness,need_infection,injury_leg,injury_arms,bleeding_per_second,body_immobile,body_downed,died_at_ms,respawn_at_ms,death_id)
            SELECT ?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,? WHERE EXISTS(SELECT 1 FROM npc_engine.scope WHERE server_key=? AND world=? AND epoch=? FOR SHARE)
            ON CONFLICT(server_key,world,npc_key) DO UPDATE SET epoch=EXCLUDED.epoch,mutation_revision=EXCLUDED.mutation_revision,
                lifecycle=EXCLUDED.lifecycle,activations=EXCLUDED.activations,profile_revision=EXCLUDED.profile_revision,
                x=EXCLUDED.x,y=EXCLUDED.y,z=EXCLUDED.z,retired=EXCLUDED.retired,updated_at=now(),
                physical_version=EXCLUDED.physical_version,
                state_revision=EXCLUDED.state_revision,
                body_health=EXCLUDED.body_health,
                body_endurance=EXCLUDED.body_endurance,
                need_hunger=EXCLUDED.need_hunger,
                need_thirst=EXCLUDED.need_thirst,
                need_fatigue=EXCLUDED.need_fatigue,
                need_pain=EXCLUDED.need_pain,
                need_cold=EXCLUDED.need_cold,
                need_fear=EXCLUDED.need_fear,
                need_sickness=EXCLUDED.need_sickness,
                need_dirtiness=EXCLUDED.need_dirtiness,
                need_infection=EXCLUDED.need_infection,
                injury_leg=EXCLUDED.injury_leg,
                injury_arms=EXCLUDED.injury_arms,
                bleeding_per_second=EXCLUDED.bleeding_per_second,
                body_immobile=EXCLUDED.body_immobile,
                body_downed=EXCLUDED.body_downed,died_at_ms=EXCLUDED.died_at_ms,respawn_at_ms=EXCLUDED.respawn_at_ms,death_id=EXCLUDED.death_id
            WHERE npc_engine.runtime_state.epoch<EXCLUDED.epoch OR (npc_engine.runtime_state.epoch=EXCLUDED.epoch AND npc_engine.runtime_state.mutation_revision<EXCLUDED.mutation_revision)
            """,List.of(server,world,d.key(),epoch,state.revision(),state.lifecycle().name(),state.activations(),state.profileRevision(),state.x(),state.y(),state.z(),state.retired(),
                HumanState.VERSION,p.revision(),v.health(),v.endurance(),v.hunger(),v.thirst(),v.fatigue(),v.pain(),v.cold(),v.fear(),v.sickness(),v.dirtiness(),v.infection(),i.leg(),i.arms(),i.bleedingPerSecond(),i.immobile(),i.downed(),state.death().diedAtMs(),state.death().respawnAtMs(),state.death().deathId(),server,world,epoch));
        return List.of(definition,snapshot);
    }
    private static void insertDefinition(Connection c,String server,String world,ServerHumanDefinition d,boolean active)throws SQLException {
        try(var s=statement(c,"""
            INSERT INTO npc_engine.instance(server_key,world,npc_key,username,display_name,profile_id,home_x,home_y,home_z,facing,female,outfit,desired_active,respawn_profile_id,loot_table_id)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(server_key,world,npc_key) DO NOTHING
            """,server,world,d.key(),d.username(),d.displayName(),d.profileId(),d.x(),d.y(),d.z(),d.facing().name(),d.female(),d.outfit(),active,d.deathPolicy().respawnProfile(),d.deathPolicy().loot().id())){s.executeUpdate();}
    }
    private List<Restored> readInstances()throws SQLException {
        var result=new ArrayList<Restored>();
        try(var s=statement(connection,"""
            SELECT i.npc_key,i.username,i.display_name,i.home_x,i.home_y,i.home_z,i.facing,i.female,i.outfit,i.profile_id,i.desired_active,
                r.lifecycle,r.activations,r.profile_revision,r.x,r.y,r.z,r.mutation_revision,r.retired,
                r.physical_version,r.state_revision,r.body_health,r.body_endurance,r.need_hunger,r.need_thirst,r.need_fatigue,r.need_pain,r.need_cold,r.need_fear,r.need_sickness,r.need_dirtiness,r.need_infection,r.injury_leg,r.injury_arms,r.bleeding_per_second,r.body_immobile,r.body_downed,
                r.died_at_ms,r.respawn_at_ms,r.death_id,i.respawn_profile_id,i.loot_table_id,COALESCE(squad.squad_id, '')
            FROM npc_engine.instance i LEFT JOIN npc_engine.runtime_state r USING(server_key,world,npc_key)
            LEFT JOIN npc_engine.combat_squad_member squad ON squad.server_key=i.server_key AND squad.npc_key=i.npc_key
            WHERE i.server_key=? AND i.world=? ORDER BY i.npc_key LIMIT 257
            """,server,world);var r=s.executeQuery()) {
            while(r.next()) {
                if(result.size()>=256)throw new SQLException("NPC instance limit exceeded","22023");
                var d=new ServerHumanDefinition(r.getString(1),r.getString(2),r.getString(3),r.getFloat(4),r.getFloat(5),r.getInt(6),IsoDirections.valueOf(r.getString(7)),r.getBoolean(8),r.getString(9),r.getString(10),ApocBRNpcMortality.read(connection,r.getString(41),r.getString(42)),readGroup(connection,server,r.getString(1)),r.getString(43));
                String life=r.getString(12);boolean fresh=life==null;
                if(!fresh&&r.getInt(20)!=HumanState.VERSION)throw new SQLException("Unsupported NPC physical state version","22023");
                var physical=fresh?HumanState.INITIAL:new HumanState(r.getLong(21),
                    new HumanState.Vitals(r.getFloat(22),r.getFloat(23),r.getFloat(24),r.getFloat(25),r.getFloat(26),r.getFloat(27),r.getFloat(28),r.getFloat(29),r.getFloat(30),r.getFloat(31),r.getFloat(32)),
                    new HumanState.Injuries(r.getFloat(33),r.getFloat(34),r.getFloat(35),r.getBoolean(36),r.getBoolean(37)));
                var death=fresh?cloud.apocalipse.pz.agent.features.npc.death.HumanDeathState.NONE:new cloud.apocalipse.pz.agent.features.npc.death.HumanDeathState(r.getLong(38),r.getLong(39),r.getString(40));
                var state=new State(d,fresh?HumanLifecycle.State.DORMANT:HumanLifecycle.State.valueOf(life),r.getInt(13),r.getInt(14),fresh?d.x():r.getFloat(15),fresh?d.y():r.getFloat(16),fresh?d.z():r.getInt(17),Math.max(1,r.getLong(18)),r.getBoolean(19),physical,death);
                result.add(new Restored(state,r.getBoolean(11)&&(fresh||state.lifecycle()==HumanLifecycle.State.ACTIVE||state.lifecycle()==HumanLifecycle.State.SPAWNING||state.lifecycle()==HumanLifecycle.State.DEAD)));
            }
        }
        return List.copyOf(result);
    }
    static List<HumanProfile> readProfiles(Connection connection)throws SQLException {
        var result=new ArrayList<HumanProfile>();
        try(var s=statement(connection,"""
            SELECT p.profile_id,p.current_revision,r.dialogue_enabled,r.trading_enabled,r.greeting_key,r.announcement_provider,r.perception_radius,r.perception_interval_ms,r.require_los,r.god_mode,r.ghost_mode,r.invisible,r.health_multiplier,r.combat_rating,r.melee_enabled
            FROM npc_engine.profile p JOIN npc_engine.profile_revision r ON r.profile_id=p.profile_id AND r.revision=p.current_revision ORDER BY p.profile_id LIMIT 257
            """);var rows=s.executeQuery()) {
            while(rows.next()) {
                if(result.size()>=256)throw new SQLException("NPC profile limit exceeded","22023");
                String id=rows.getString(1);int revision=rows.getInt(2);
                var bindings=new ArrayList<HumanModuleBinding>();
                try(var m=statement(connection,"SELECT module_id,priority,cycle_ms FROM npc_engine.profile_module WHERE profile_id=? AND revision=? AND enabled ORDER BY priority,module_id LIMIT 17",id,revision);var mr=m.executeQuery()) {
                    while(mr.next()) {
                        if(bindings.size()>=16)throw new SQLException("NPC module limit exceeded","22023");
                        String module=mr.getString(1);var parameters=new HashMap<String,Long>();
                        try(var v=statement(connection,"SELECT parameter_key,value_ms FROM npc_engine.profile_parameter WHERE profile_id=? AND revision=? AND module_id=? LIMIT 17",id,revision,module);var vr=v.executeQuery()){
                            while(vr.next())parameters.put(vr.getString(1),vr.getLong(2));
                        }
                        bindings.add(new HumanModuleBinding(module,mr.getInt(2),mr.getInt(3),parameters));
                    }
                }
                result.add(new HumanProfile(id,revision,"modules",Map.of(),rows.getString(5),rows.getString(6),rows.getBoolean(3),rows.getBoolean(4),bindings,rows.getDouble(7),rows.getInt(8),rows.getBoolean(9),readWalkingPatterns(connection,id,revision),
                    new cloud.apocalipse.pz.agent.features.npc.profiles.HumanCheats(rows.getBoolean(10),rows.getBoolean(11),rows.getBoolean(12)),readSurvival(connection,id,revision,bindings),ApocBRNpcRelationships.policy(connection,id,revision,bindings),rows.getDouble(13),
                    new cloud.apocalipse.pz.agent.features.npc.brain.CombatRating(rows.getInt(14),rows.getBoolean(15))));
            }
        }
        return List.copyOf(result);
    }
    static cloud.apocalipse.pz.agent.features.npc.groups.HumanGroupMembership readGroup(Connection connection,String server,String npc)throws SQLException{
        try(var s=statement(connection,"SELECT group_id,slot_index FROM npc_engine.patrol_group_member WHERE server_key=? AND npc_key=?",server,npc);var r=s.executeQuery()){
            return r.next()?new cloud.apocalipse.pz.agent.features.npc.groups.HumanGroupMembership(r.getString(1),r.getInt(2)):cloud.apocalipse.pz.agent.features.npc.groups.HumanGroupMembership.NONE;
        }
    }
    static cloud.apocalipse.pz.agent.features.npc.survival.SurvivalSettings readSurvival(Connection connection,String profile,int revision,List<HumanModuleBinding> bindings)throws SQLException {
        try(var s=statement(connection,"SELECT crowd_count,crowd_radius,retreat_health,reengage_health,retreat_endurance,reengage_endurance,retreat_distance,safe_distance,safe_hold_ms,minimum_retreat_ms,retry_ms,route_timeout_ms FROM npc_engine.profile_survival WHERE profile_id=? AND revision=?",profile,revision);var r=s.executeQuery()){
            if(r.next())return new cloud.apocalipse.pz.agent.features.npc.survival.SurvivalSettings(r.getInt(1),r.getInt(2),r.getDouble(3),r.getDouble(4),r.getDouble(5),r.getDouble(6),r.getInt(7),r.getInt(8),r.getInt(9),r.getInt(10),r.getInt(11),r.getInt(12));
            if(bindings.stream().anyMatch(b->b.moduleId().equals("survival")))throw new SQLException("Missing survival settings","22023");
            return cloud.apocalipse.pz.agent.features.npc.survival.SurvivalSettings.DEFAULT;
        }
    }
    static java.util.List<cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec> readWalkingPatterns(Connection connection,String profile,int revision)throws SQLException {
        var result=new java.util.ArrayList<cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec>();
        try(var s=statement(connection,"SELECT slot_id,pattern_id,radius_tiles,x1,y1,x2,y2 FROM npc_engine.profile_movement_pattern WHERE profile_id=? AND revision=? ORDER BY slot_id LIMIT 9",profile,revision);var rows=s.executeQuery()) {
            while(rows.next()) {
                if(result.size()>=8)throw new SQLException("Too many walking pattern slots","22023");
                String slot=rows.getString(1);var points=new java.util.ArrayList<cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point>();
                try(var p=statement(connection,"SELECT point_index,x,y,z FROM npc_engine.profile_movement_point WHERE profile_id=? AND revision=? AND slot_id=? ORDER BY point_index LIMIT 33",profile,revision,slot);var pr=p.executeQuery()) {
                    while(pr.next()) {
                        if(points.size()>=32||pr.getInt(1)!=points.size())throw new SQLException("Invalid walking waypoints","22023");
                        points.add(new cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point(pr.getInt(2),pr.getInt(3),pr.getInt(4)));
                    }
                }
                var area=rows.getObject(4)==null?null:new cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Area(rows.getInt(4),rows.getInt(5),rows.getInt(6),rows.getInt(7));
                result.add(new cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec(slot,rows.getString(2),rows.getInt(3),points,area));
            }
        }
        return List.copyOf(result);
    }
    static void materializeServerSpawns(Connection connection,String server,String world)throws SQLException {
        try(var s=statement(connection,"""
            INSERT INTO npc_engine.instance(server_key,world,npc_key,username,display_name,profile_id,home_x,home_y,home_z,facing,female,outfit,desired_active)
            SELECT server_key,?,npc_key,username,display_name,profile_id,home_x,home_y,home_z,facing,female,outfit,desired_active
            FROM npc_engine.server_spawn WHERE server_key=?
            ON CONFLICT(server_key,world,npc_key) DO NOTHING
            """,world,server)) { s.executeUpdate(); }
    }
    static PreparedStatement statement(Connection c,String sql,Object...values)throws SQLException {
        var s=c.prepareStatement(sql);try{s.setQueryTimeout(2);for(int i=0;i<values.length;i++)s.setObject(i+1,values[i]);return s;}catch(SQLException failure){s.close();throw failure;}
    }
    /** Invoked before the shared journal drains/closes. All values were already detached on the simulation thread. */
    public static synchronized void shutdown() {
        var current=instance;if(current==null)return;
        current.stopping=true;current.worker.interrupt();
        try{current.worker.join(10000);}catch(InterruptedException failure){Thread.currentThread().interrupt();}
        if(current.worker.isAlive())throw new IllegalStateException("NPC persistence worker did not stop before journal shutdown");
        // A fail-closed runtime may still accept explicit administrative retirements.
        if(current.initialized)current.flush();
        instance=null;
    }
}
