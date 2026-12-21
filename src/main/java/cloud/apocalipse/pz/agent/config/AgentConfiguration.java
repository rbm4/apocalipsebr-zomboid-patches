package cloud.apocalipse.pz.agent.config;

import java.io.InputStream;
import java.net.URI;
import java.util.Map;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

public record AgentConfiguration(String profile, URI telemetryEndpoint, URI restartEndpoint, boolean restartEnabled) {
    /** BeyondMastery server bridge and carry experiment. Disable with {@code -Dapocbr.beyondMastery.enabled=false}. */
    public static final String BEYOND_MASTERY_ENABLED = "apocbr.beyondMastery.enabled";

    public static boolean beyondMasteryEnabled() {
        return Boolean.parseBoolean(systemProperty(BEYOND_MASTERY_ENABLED, "true"));
    }

    /** PostgreSQL persistence diagnostics, enabled by default. Disable with {@code -Dapocbr.postgres.verboseDiagnostics=false}. */
    public static final String POSTGRES_VERBOSE_DIAGNOSTICS_PROPERTY = "apocbr.postgres.verboseDiagnostics";
    private static final boolean POSTGRES_VERBOSE_DIAGNOSTICS =
        Boolean.parseBoolean(systemProperty(POSTGRES_VERBOSE_DIAGNOSTICS_PROPERTY, "true"));

    public static boolean postgresVerboseDiagnostics() { return POSTGRES_VERBOSE_DIAGNOSTICS; }

    /** Per-kind scheduler callback timing. Enable with {@code -Dapocbr.telemetry.movingObjects.enabled=true}. */
    public static final String MOVING_OBJECT_TELEMETRY_PROPERTY = "apocbr.telemetry.movingObjects.enabled";

    public static boolean movingObjectTelemetryEnabled() {
        return Boolean.parseBoolean(systemProperty(MOVING_OBJECT_TELEMETRY_PROPERTY, "false"));
    }

    /** XML hotfix: {@code -Dapocbr.hotfixes.xmlCaseInsensitive.enabled=true}; defaults to enabled. */
    public static final String XML_CASE_INSENSITIVE_HOTFIX_PROPERTY = "apocbr.hotfixes.xmlCaseInsensitive.enabled";
    /** Optional animation folders hotfix, defaults to enabled. Disable with {@code -Dapocbr.hotfixes.optionalAnimationFolders.enabled=false}. */
    public static final String OPTIONAL_ANIMATION_FOLDERS_HOTFIX_PROPERTY = "apocbr.hotfixes.optionalAnimationFolders.enabled";
    /** Asset diagnostics hotfix, defaults to enabled. Disable with {@code -Dapocbr.hotfixes.assetLogs.enabled=false}. */
    public static final String ASSET_LOGS_HOTFIX_PROPERTY = "apocbr.hotfixes.assetLogs.enabled";
    /** Server packet diagnostics: {@code -Dapocbr.networkDiagnostics.enabled=true}; defaults to enabled. */
    public static final String NETWORK_DIAGNOSTICS_PROPERTY = "apocbr.networkDiagnostics.enabled";

    /** Zombie culling port, defaults to enabled. Set {@code -Dapocbr.optimization.zombieCulling.enabled=false} to disable. */
    public static final String ZOMBIE_CULLING_OPTIMIZATION = "apocbr.optimization.zombieCulling.enabled";
    /** Lua dispatch port, defaults to enabled. Set {@code -Dapocbr.optimization.luaDispatch.enabled=false} to disable. */
    public static final String LUA_DISPATCH_OPTIMIZATION = "apocbr.optimization.luaDispatch.enabled";
    /** Player proximity port, defaults to enabled. Set {@code -Dapocbr.optimization.playerNearVehicle.enabled=false} to disable. */
    public static final String PLAYER_NEAR_VEHICLE_OPTIMIZATION = "apocbr.optimization.playerNearVehicle.enabled";
    /** Zombie packet preparation port, defaults to enabled. Set {@code -Dapocbr.optimization.zombiePacket.enabled=false} to disable. */
    public static final String ZOMBIE_PACKET_OPTIMIZATION = "apocbr.optimization.zombiePacket.enabled";
    /** Thermal clothing port, defaults to enabled. Set {@code -Dapocbr.optimization.thermalClothing.enabled=false} to disable. */
    public static final String THERMAL_CLOTHING_OPTIMIZATION = "apocbr.optimization.thermalClothing.enabled";
    /** Character stat lookup defaults on. Disable with {@code -Dapocbr.optimization.characterStats.enabled=false}. */
    public static final String CHARACTER_STATS_OPTIMIZATION = "apocbr.optimization.characterStats.enabled";
    /** Actor update allocation reduction defaults on. Disable with {@code -Dapocbr.optimization.actorUpdateAllocation.enabled=false}. */
    public static final String ACTOR_UPDATE_ALLOCATION_OPTIMIZATION = "apocbr.optimization.actorUpdateAllocation.enabled";
    /** Dedicated parked-vehicle cadence defaults on. Disable with {@code -Dapocbr.optimization.parkedVehicle.enabled=false}. */
    public static final String PARKED_VEHICLE_OPTIMIZATION = "apocbr.optimization.parkedVehicle.enabled";

    /** Animal growth gene key defaults on. Disable with {@code -Dapocbr.optimization.animalGrowthGene.enabled=false}. */
    public static final String ANIMAL_GROWTH_GENE_OPTIMIZATION = "apocbr.optimization.animalGrowthGene.enabled";
    /** Dedicated animal LOS port. Disable with {@code -Dapocbr.optimization.animalPerception.enabled=false}. */
    public static final String ANIMAL_PERCEPTION_OPTIMIZATION = "apocbr.optimization.animalPerception.enabled";
    /** Dedicated animal LOS cadence. Set with {@code -Dapocbr.animalLos.intervalTicks=10}; minimum one. */
    public static final String ANIMAL_LOS_INTERVAL_TICKS_PROPERTY = "apocbr.animalLos.intervalTicks";
    /** Chunk blend direction reuse defaults on. Disable with {@code -Dapocbr.optimization.blendDirections.enabled=false}. */
    public static final String BLEND_DIRECTIONS_OPTIMIZATION = "apocbr.optimization.blendDirections.enabled";
    /** Primitive LOS buckets default on. Disable with {@code -Dapocbr.optimization.perceptionBuckets.enabled=false}. */
    public static final String PERCEPTION_BUCKETS_OPTIMIZATION = "apocbr.optimization.perceptionBuckets.enabled";

    /** Primitive region cell lookup defaults on. Disable with {@code -Dapocbr.optimization.regionCellLookup.enabled=false}. */
    public static final String REGION_CELL_LOOKUP_OPTIMIZATION = "apocbr.optimization.regionCellLookup.enabled";

    /** Chunk integration container checks default on. Disable with {@code -Dapocbr.optimization.chunkContainers.enabled=false}. */
    public static final String CHUNK_CONTAINER_OPTIMIZATION = "apocbr.optimization.chunkContainers.enabled";
    /** Chunk detachment adjacency cleanup defaults on. Disable with {@code -Dapocbr.optimization.chunkAdjacency.enabled=false}. */
    public static final String CHUNK_ADJACENCY_OPTIMIZATION = "apocbr.optimization.chunkAdjacency.enabled";

    /** Opt-in local client frame telemetry. Enable with {@code -Dapocbr.clientTelemetry.enabled=true}. */
    public static final String CLIENT_TELEMETRY_ENABLED = "apocbr.clientTelemetry.enabled";

    /** Local frame summary destination. Set with {@code -Dapocbr.clientTelemetry.path=<file>}. */
    public static final String CLIENT_TELEMETRY_PATH = "apocbr.clientTelemetry.path";

    public static boolean clientTelemetryEnabled() {
        return Boolean.parseBoolean(systemProperty(CLIENT_TELEMETRY_ENABLED, "false"));
    }

    public static String clientTelemetryPath() {
        return systemProperty(CLIENT_TELEMETRY_PATH, "");
    }

    /** Opt-in client chunk-map cap. Enable with {@code -Dapocbr.optimization.clientChunkMap.enabled=true}. */
    public static final String CLIENT_CHUNK_MAP_OPTIMIZATION = "apocbr.optimization.clientChunkMap.enabled";

    public static boolean clientChunkMapOptimizationEnabled() {
        return Boolean.parseBoolean(systemProperty(CLIENT_CHUNK_MAP_OPTIMIZATION, "false"));
    }

    /** Experimental client Lua prefetch. Enable with {@code -Dapocbr.experimental.asyncLuaPreparation.enabled=true}. */
    public static final String ASYNC_LUA_PREPARATION_PROPERTY = "apocbr.experimental.asyncLuaPreparation.enabled";

    public static boolean asyncLuaPreparationEnabled() {
        return Boolean.parseBoolean(systemProperty(ASYNC_LUA_PREPARATION_PROPERTY, "false"));
    }

    /** Client Lua prefetch hints from the launcher. Set {@code -Dapocbr.experimental.asyncLuaPreparation.modsToWarm=ModA;ModB}. */
    public static final String ASYNC_LUA_MODS_TO_WARM_PROPERTY = "apocbr.experimental.asyncLuaPreparation.modsToWarm";

    public static String asyncLuaModsToWarm() {
        return systemProperty(ASYNC_LUA_MODS_TO_WARM_PROPERTY, "");
    }

    /** Client startup XML/script parser reuse. Set {@code -Dapocbr.clientAssetPrewarm.enabled=false} to disable. */
    public static final String CLIENT_ASSET_PREWARM_PROPERTY = "apocbr.clientAssetPrewarm.enabled";

    public static boolean clientAssetPrewarmEnabled() {
        return Boolean.parseBoolean(systemProperty(CLIENT_ASSET_PREWARM_PROPERTY,
            Boolean.toString(systemProperty(LAUNCHER_PROFILE_MODS_PROPERTY) != null)));
    }

    /** Opt-in scoped mod room commits. Enable with {@code -Dapocbr.optimization.scopedRoomCommit.enabled=true}. */
    public static final String SCOPED_ROOM_COMMIT = "apocbr.optimization.scopedRoomCommit.enabled";

    public static boolean scopedRoomCommitEnabled() {
        return Boolean.parseBoolean(systemProperty(SCOPED_ROOM_COMMIT, "false"));
    }

    /** Opt-in indexed room validation. Enable with {@code -Dapocbr.optimization.roomIdValidation.enabled=true}. */
    public static final String ROOM_ID_VALIDATION_OPTIMIZATION = "apocbr.optimization.roomIdValidation.enabled";

    public static boolean roomIdValidationOptimizationEnabled() {
        return Boolean.parseBoolean(systemProperty(ROOM_ID_VALIDATION_OPTIMIZATION, "false"));
    }

    /** Missing building region assignment hotfix. Disable with {@code -Dapocbr.hotfixes.buildingRegionDiscard.enabled=false}. Defaults on. */
    public static final String BUILDING_REGION_DISCARD_HOTFIX = "apocbr.hotfixes.buildingRegionDiscard.enabled";

    /** Opt-in local building reconciliation indexes. Enable with {@code -Dapocbr.optimization.clientBuildingReconciliation.enabled=true}. */
    public static final String CLIENT_BUILDING_RECONCILIATION_OPTIMIZATION =
        "apocbr.optimization.clientBuildingReconciliation.enabled";

    public static boolean clientBuildingReconciliationOptimizationEnabled() {
        return Boolean.parseBoolean(systemProperty(CLIENT_BUILDING_RECONCILIATION_OPTIMIZATION, "false"));
    }

    /** Opt-in frame relevance index. Enable with {@code -Dapocbr.optimization.cellRelevance.enabled=true}. */
    public static final String CELL_RELEVANCE_OPTIMIZATION = "apocbr.optimization.cellRelevance.enabled";

    /** Opt-in same-cell perimeter lookups. Enable with {@code -Dapocbr.optimization.cellBorder.enabled=true}. */
    public static final String CELL_BORDER_OPTIMIZATION = "apocbr.optimization.cellBorder.enabled";
    /** Server cell perimeter reuse and final pointer rebuild, controlled by {@code -Dapocbr.optimization.cellPerimeter.enabled=false}. */
    public static final String CELL_PERIMETER_OPTIMIZATION = "apocbr.optimization.cellPerimeter.enabled";

    /** Directed perimeter matrix reuse defaults on. Disable with {@code -Dapocbr.optimization.cellPerimeter.pairReuse=false}. */
    public static final String CELL_PERIMETER_PAIR_REUSE = "apocbr.optimization.cellPerimeter.pairReuse";

    public static boolean cellPerimeterPairReuseEnabled() {
        return Boolean.parseBoolean(systemProperty(CELL_PERIMETER_PAIR_REUSE, "true"));
    }

    public static boolean cellRelevanceOptimizationEnabled() {
        return Boolean.parseBoolean(systemProperty(CELL_RELEVANCE_OPTIMIZATION, "false"));
    }

    public static boolean cellBorderOptimizationEnabled() {
        return Boolean.parseBoolean(systemProperty(CELL_BORDER_OPTIMIZATION, "false"));
    }

    public static boolean cellPerimeterOptimizationEnabled() {
        return Boolean.parseBoolean(systemProperty(CELL_PERIMETER_OPTIMIZATION, "true"));
    }

    /** Engine entity removal index defaults on. Disable with {@code -Dapocbr.optimization.entityRemoval.enabled=false}. */
    public static final String ENTITY_REMOVAL_OPTIMIZATION = "apocbr.optimization.entityRemoval.enabled";
    /** On-demand entity bucket positions default on. Disable with {@code -Dapocbr.optimization.entityBucketRemoval.enabled=false}. */
    public static final String ENTITY_BUCKET_REMOVAL_OPTIMIZATION = "apocbr.optimization.entityBucketRemoval.enabled";

    public static boolean entityBucketRemovalIndexEnabled() {
        return optimizationEnabled(ENTITY_BUCKET_REMOVAL_OPTIMIZATION);
    }

    /** Entity catch-up and meta cadence default on. Disable with {@code -Dapocbr.optimization.entitySimulation.enabled=false}. */
    public static final String ENTITY_SIMULATION_OPTIMIZATION = "apocbr.optimization.entitySimulation.enabled";
    /** Entity simulation port, JVM argument {@code -Dapocbr.metaSimulationInterval=10}. */
    public static final String META_SIMULATION_INTERVAL_PROPERTY = "apocbr.metaSimulationInterval";
    /** Dedicated-server LOS workers default on. Disable with {@code -Dapocbr.optimization.serverLos.enabled=false}. */
    public static final String SERVER_LOS_OPTIMIZATION = "apocbr.optimization.serverLos.enabled";
    /** Server LOS port, JVM argument {@code -Dapocbr.los.workerThreads=4}, bounded by vanilla slots. */
    public static final String LOS_WORKER_THREADS_PROPERTY = "apocbr.los.workerThreads";
    /** Server LOS port, JVM argument {@code -Dapocbr.los.queueCapacity=256}. */
    public static final String LOS_QUEUE_CAPACITY_PROPERTY = "apocbr.los.queueCapacity";
    /** Server LOS port, JVM argument {@code -Dapocbr.los.intervalMs=2000}. */
    public static final String LOS_INTERVAL_PROPERTY = "apocbr.los.intervalMs";
    /** Async zombie transmission defaults on. Disable with {@code -Dapocbr.optimization.zombieAsyncSend.enabled=false}. */
    public static final String ZOMBIE_ASYNC_SEND_OPTIMIZATION = "apocbr.optimization.zombieAsyncSend.enabled";
    /** Async chunk replies default on. Disable with {@code -Dapocbr.optimization.chunkAsyncSend.enabled=false}. */
    public static final String CHUNK_ASYNC_SEND_OPTIMIZATION = "apocbr.optimization.chunkAsyncSend.enabled";
    /** Async zombie transmission, JVM argument {@code -Dapocbr.zombiePacketWorkers=6}. */
    public static final String ZOMBIE_SEND_WORKERS_PROPERTY = "apocbr.zombiePacketWorkers";
    /** Async zombie transmission, JVM argument {@code -Dapocbr.zombieSendCapacity=64}. */
    public static final String ZOMBIE_SEND_CAPACITY_PROPERTY = "apocbr.zombieSendCapacity";

    public static int animalLosIntervalTicks() {
        return Math.max(1, integerProperty(System.getProperties(), ANIMAL_LOS_INTERVAL_TICKS_PROPERTY, 10));
    }

    public static boolean optimizationEnabled(String property) {
        return Boolean.parseBoolean(systemProperty(property, "true"));
    }

    /** Java pathfinding lock: {@code -Dapocbr.pathfinding.forceJava=false} restores vanilla selection. Defaults true. */
    public static final String FORCE_JAVA_PATHFINDING_PROPERTY = "apocbr.pathfinding.forceJava";

    public static boolean forceJavaPathfinding() {
        return Boolean.parseBoolean(systemProperty(FORCE_JAVA_PATHFINDING_PROPERTY, "true"));
    }

    /** NPC engine: JVM argument {@code -Dapocbr.npc.enabled=true}; actor/planner hooks, default true. */
    public static final String NPC_ENABLED_PROPERTY = "apocbr.npc.enabled";
    /** NPC engine: JVM argument {@code -Dapocbr.npc.async=false}; default true, detached planning only. */
    public static final String NPC_ASYNC_PROPERTY = "apocbr.npc.async";

    public static NpcSettings npcSettings() {
        return new NpcSettings(Boolean.parseBoolean(systemProperty(NPC_ENABLED_PROPERTY, "true")),
            Boolean.parseBoolean(systemProperty(NPC_ASYNC_PROPERTY, "true")));
    }

    /** NPC engine: supported JVM argument {@code -Dapocbr.guide.enabled=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_GUIDE_ENABLED = "apocbr.guide.enabled";
    /** NPC engine: supported JVM argument {@code -Dapocbr.guide.facing=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_GUIDE_FACING = "apocbr.guide.facing";
    /** NPC engine: supported JVM argument {@code -Dapocbr.guide.female=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_GUIDE_FEMALE = "apocbr.guide.female";
    /** NPC engine: supported JVM argument {@code -Dapocbr.guide.name=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_GUIDE_NAME = "apocbr.guide.name";
    /** NPC engine: supported JVM argument {@code -Dapocbr.guide.outfit=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_GUIDE_OUTFIT = "apocbr.guide.outfit";
    /** NPC engine: supported JVM argument {@code -Dapocbr.guide.profile=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_GUIDE_PROFILE = "apocbr.guide.profile";
    /** NPC engine: supported JVM argument {@code -Dapocbr.guide.trade.enabled=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_GUIDE_TRADE_ENABLED = "apocbr.guide.trade.enabled";
    /** NPC engine: supported JVM argument {@code -Dapocbr.guide.x=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_GUIDE_X = "apocbr.guide.x";
    /** NPC engine: supported JVM argument {@code -Dapocbr.guide.y=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_GUIDE_Y = "apocbr.guide.y";
    /** NPC engine: supported JVM argument {@code -Dapocbr.guide.z=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_GUIDE_Z = "apocbr.guide.z";
    /** NPC engine: supported JVM argument {@code -Dapocbr.npc.combat.testWeapon=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_NPC_COMBAT_TESTWEAPON = "apocbr.npc.combat.testWeapon";
    /** NPC engine: supported JVM argument {@code -Dapocbr.npc.language=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_NPC_LANGUAGE = "apocbr.npc.language";
    /** NPC engine: supported JVM argument {@code -Dapocbr.npc.logLevel=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_NPC_LOGLEVEL = "apocbr.npc.logLevel";
    /** NPC seating: `-Dapocbr.npc.seatingDebug=true` enables chair discovery and seating diagnostics. Defaults to false. */
    public static final String NPC_SEATING_DEBUG_PROPERTY = "apocbr.npc.seatingDebug";
    /** NPC engine: supported JVM argument {@code -Dapocbr.npc.persistence.checkpointMs=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_NPC_PERSISTENCE_CHECKPOINTMS = "apocbr.npc.persistence.checkpointMs";
    /** NPC engine: supported JVM argument {@code -Dapocbr.npc.persistence.enabled=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_NPC_PERSISTENCE_ENABLED = "apocbr.npc.persistence.enabled";
    /** NPC kill quests: supported JVM argument {@code -Dapocbr.npc.quests.enabled=true}; requires NPC and PostgreSQL persistence. */
    public static final String NPC_ARG_APOCBR_NPC_QUESTS_ENABLED = "apocbr.npc.quests.enabled";
    /** NPC engine: supported JVM argument {@code -Dapocbr.npc.playerHitTrace=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_NPC_PLAYERHITTRACE = "apocbr.npc.playerHitTrace";
    /** NPC engine: supported JVM argument {@code -Dapocbr.npc.serverKey=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_NPC_SERVERKEY = "apocbr.npc.serverKey";
    /** NPC engine: supported JVM argument {@code -Dapocbr.npc.zombieControl=...}; legacy-compatible setting. */
    public static final String NPC_ARG_APOCBR_NPC_ZOMBIECONTROL = "apocbr.npc.zombieControl";
    /** NPC encounters: {@code -Dapocbr.npc.zombieControl.nativeSimulation=false} selects the previous movement driver. */
    public static final String NPC_NATIVE_ZOMBIE_SIMULATION = "apocbr.npc.zombieControl.nativeSimulation";
    /** NPC zombie authority: {@code -Dapocbr.npc.zombieHandoffTrace=true} traces the transfer on servers and agent-equipped clients. */
    public static final String NPC_ZOMBIE_HANDOFF_TRACE = "apocbr.npc.zombieHandoffTrace";

    public static boolean npcZombieHandoffTrace() {
        return Boolean.parseBoolean(systemProperty(NPC_ZOMBIE_HANDOFF_TRACE, "false"));
    }
    /** Human NPC locomotion: {@code -Dapocbr.npc.nativeHumanStride=false} selects fixed-speed route movement. */
    public static final String NPC_NATIVE_HUMAN_STRIDE = "apocbr.npc.nativeHumanStride";
    public static boolean booleanProperty(String name) { return Boolean.parseBoolean(systemProperty(name, "true")); }

    public record NpcSettings(boolean enabled, boolean asynchronous) { }
    /** NPC persistence: JVM argument {@code -Dapocbr.npc.journalDirectory=<directory>}; server/world subdirectories are isolated. */
    public static final String NPC_JOURNAL_DIRECTORY_PROPERTY="apocbr.npc.journalDirectory";
    /** NPC actor runtime: JVM argument {@code -Dapocbr.npc.actors.enabled=false}; default true when NPC module is enabled. */
    public static final String NPC_ACTORS_ENABLED_PROPERTY="apocbr.npc.actors.enabled";
    public static boolean npcActorsEnabled(){return Boolean.parseBoolean(systemProperty(NPC_ACTORS_ENABLED_PROPERTY,"true"));}

    /** JVM argument {@code -Dapocbr.profile}; selects the YAML profile loaded by the agent. */
    public static final String PROFILE_PROPERTY = "apocbr.profile";
    /** JVM argument {@code -Dapocbr.apiKey=...}; shared credential for telemetry, Workshop restart,
     * server Lua API requests, radio delivery, and Steam login redemption. */
    public static final String API_KEY_PROPERTY = "apocbr.apiKey";
    /** JVM argument {@code -Dapocbr.telemetry.endpoint}; overrides the telemetry endpoint. */
    public static final String TELEMETRY_ENDPOINT_PROPERTY = "apocbr.telemetry.endpoint";
    /** JVM argument {@code -Dapocbr.telemetry.gameVersion}; overrides the telemetry game-version label. */
    public static final String TELEMETRY_GAME_VERSION_PROPERTY = "apocbr.telemetry.gameVersion";
    /** Callback telemetry: JVM argument {@code -Dapocbr.telemetry.lua.enabled=false} disables Kahlua attribution. */
    public static final String TELEMETRY_LUA_PROPERTY = "apocbr.telemetry.lua.enabled";
    /** Workshop checks: JVM argument {@code -Dapocbr.workshop.asyncCheck.enabled=false} restores vanilla checking. */
    public static final String WORKSHOP_ASYNC_CHECK_PROPERTY = "apocbr.workshop.asyncCheck.enabled";
    /** JVM argument {@code -Dapocbr.restart.enabled}; overrides the YAML restart-notifier setting. */
    public static final String RESTART_ENABLED_PROPERTY = "apocbr.restart.enabled";
    /** JVM argument {@code -Dapocbr.restart.url}; overrides the restart endpoint. */
    public static final String RESTART_URL_PROPERTY = "apocbr.restart.url";

    /** PostgreSQL feature: JVM argument {@code -Dapocbr.postgres.enabled=true}. */
    public static final String POSTGRES_ENABLED_PROPERTY = "apocbr.postgres.enabled";
    /** PostgreSQL feature: JVM argument {@code -Dapocbr.postgres.url=jdbc:postgresql://...}. */
    public static final String POSTGRES_URL_PROPERTY = "apocbr.postgres.url";
    /** PostgreSQL feature: JVM argument {@code -Dapocbr.postgres.poolSize=8}; range 1..32. */
    public static final String POSTGRES_POOL_SIZE_PROPERTY = "apocbr.postgres.poolSize";
    /** PostgreSQL account feature: JVM argument {@code -Dapocbr.postgres.serverDatabase.enabled=true}. */
    public static final String POSTGRES_ACCOUNTS_ENABLED_PROPERTY = "apocbr.postgres.serverDatabase.enabled";
    /** PostgreSQL login feature: JVM argument {@code -Dapocbr.postgres.loginWorkflowTimeoutMillis=5000}. */
    public static final String POSTGRES_LOGIN_WORKFLOW_PROPERTY = "apocbr.postgres.loginWorkflowTimeoutMillis";
    /** PostgreSQL login feature: JVM argument {@code -Dapocbr.postgres.loginNetworkTimeoutMillis=3000}. */
    public static final String POSTGRES_LOGIN_NETWORK_PROPERTY = "apocbr.postgres.loginNetworkTimeoutMillis";
    /** PostgreSQL journal feature: JVM argument {@code -Dapocbr.postgres.journalDirectory=<directory>}. */
    public static final String POSTGRES_JOURNAL_DIRECTORY_PROPERTY = "apocbr.postgres.journalDirectory";
    /** PostgreSQL feature: JDBC URL environment override; credentials remain outside YAML. */
    public static final String POSTGRES_URL_ENVIRONMENT = "APOCBR_POSTGRES_URL";

    /** Experimental map chunk persistence switch: -Dapocbr.experimental.postgresChunks.enabled=true. */
    public static final String POSTGRES_CHUNKS_ENABLED_PROPERTY = "apocbr.experimental.postgresChunks.enabled";
    /** Agent schema owner connection: -Dapocbr.postgres.migrationUrl=<jdbc-url>. */
    public static final String POSTGRES_MIGRATION_URL_PROPERTY = "apocbr.postgres.migrationUrl";
    /** Agent schema owner connection environment override. */
    public static final String POSTGRES_MIGRATION_URL_ENVIRONMENT = "APOCBR_POSTGRES_MIGRATION_URL";

    public static boolean postgresChunksEnabled() {
        return Boolean.parseBoolean(systemProperty(POSTGRES_CHUNKS_ENABLED_PROPERTY, "false"));
    }

    public static int postgresServerId() {
        return integerProperty(System.getProperties(), APOCBR_POSTGRES_SERVER_ID_PROPERTY, 0);
    }

    public static String postgresMigrationUrl() {
        String url = System.getenv(POSTGRES_MIGRATION_URL_ENVIRONMENT);
        return url == null || url.isBlank() ? systemProperty(POSTGRES_MIGRATION_URL_PROPERTY) : url;
    }

    /** Dictionary setup: {@code -Dapocbr.postgres.dictionary.enabled=true}; defaults to the master flag. */
    public static final String DICTIONARY_ENABLED_PROPERTY = "apocbr.postgres.dictionary.enabled";
    /** Dictionary allocation history: {@code -Dapocbr.postgres.dictionary.saveKey=...}; defaults to gameSaveWorld. */
    public static final String DICTIONARY_SAVE_KEY_PROPERTY = "apocbr.postgres.dictionary.saveKey";
    /** Dictionary namespace: {@code -Dapocbr.postgres.dictionary.namespaceId=<uuid>}; optional explicit history. */
    public static final String DICTIONARY_NAMESPACE_PROPERTY = "apocbr.postgres.dictionary.namespaceId";
    /** Dictionary publication: {@code -Dapocbr.postgres.dictionary.publicationTimeoutSeconds=30}; range 5..300. */
    public static final String DICTIONARY_PUBLICATION_TIMEOUT_PROPERTY = "apocbr.postgres.dictionary.publicationTimeoutSeconds";

    public record DictionarySettings(boolean enabled, int serverId, String saveKey,
                                     java.util.UUID namespace, int publicationTimeoutSeconds) { }

    /** Historical native decoding: {@code -Dapocbr.postgres.dictionary.decode.enabled=true}; defaults on with dictionary setup. */
    public static final String DICTIONARY_DECODE_ENABLED_PROPERTY = "apocbr.postgres.dictionary.decode.enabled";

    public static boolean dictionaryDecodeEnabled() {
        return dictionarySettings().enabled() && Boolean.parseBoolean(systemProperty(DICTIONARY_DECODE_ENABLED_PROPERTY, "true"));
    }

    /** Player reconstruction: {@code -Dapocbr.postgres.playerRelational.maxGraphMiB=128}; range 1..512. */
    public static final String PLAYER_GRAPH_MIB_PROPERTY = "apocbr.postgres.playerRelational.maxGraphMiB";
    /** Player reconstruction: {@code -Dapocbr.postgres.playerRelational.maxRows=500000}; range 1..5000000. */
    public static final String PLAYER_ROWS_PROPERTY = "apocbr.postgres.playerRelational.maxRows";
    /** Player profile encoding: {@code -Dapocbr.postgres.playerRelational.maxSourceMiB=8}; range 1..64. */
    public static final String PLAYER_SOURCE_MIB_PROPERTY = "apocbr.postgres.playerRelational.maxSourceMiB";
    public static int playerGraphBytes() { return Math.clamp(integerProperty(System.getProperties(), PLAYER_GRAPH_MIB_PROPERTY, 128), 1, 512) * 1024 * 1024; }
    public static int playerMaxRows() { return Math.clamp(integerProperty(System.getProperties(), PLAYER_ROWS_PROPERTY, 500_000), 1, 5_000_000); }
    public static int playerSourceBytes() { return Math.clamp(integerProperty(System.getProperties(), PLAYER_SOURCE_MIB_PROPERTY, 8), 1, 64) * 1024 * 1024; }

    /** Player capture: {@code -Dapocbr.postgres.playerRelational.maxSnapshotMiB=32}; range 1..128. */
    public static final String PLAYER_SNAPSHOT_MIB_PROPERTY = "apocbr.postgres.playerRelational.maxSnapshotMiB";
    /** Player capture queue: {@code -Dapocbr.postgres.playerRelational.queuedMiB=64}; range 1..512. */
    public static final String PLAYER_QUEUE_MIB_PROPERTY = "apocbr.postgres.playerRelational.queuedMiB";
    /** Player capture: {@code -Dapocbr.postgres.playerRelational.maxNodes=1000000}; range 1..5000000. */
    public static final String PLAYER_NODES_PROPERTY = "apocbr.postgres.playerRelational.maxNodes";
    /** Player graph transaction: {@code -Dapocbr.postgres.playerRelational.importWriteBudgetMs=60000}; range 1000..300000. */
    public static final String PLAYER_WRITE_BUDGET_PROPERTY = "apocbr.postgres.playerRelational.importWriteBudgetMs";
    /** Player delta cache: {@code -Dapocbr.postgres.playerRelational.mutations.cacheMiB=64}; range 1..512. */
    public static final String PLAYER_MUTATION_CACHE_PROPERTY = "apocbr.postgres.playerRelational.mutations.cacheMiB";
    /** Player scalar sampling: {@code -Dapocbr.postgres.playerRelational.mutations.sampleMs=30000}; range 1000..60000. */
    public static final String PLAYER_SAMPLE_PROPERTY = "apocbr.postgres.playerRelational.mutations.sampleMs";
    /** Player graph sampling: {@code -Dapocbr.postgres.playerRelational.mutations.reconcileMs=30000}; range 1000..60000. */
    public static final String PLAYER_RECONCILE_MILLIS_PROPERTY = "apocbr.postgres.playerRelational.mutations.reconcileMs";
    /** Player graph reconciliation: {@code -Dapocbr.postgres.playerRelational.mutations.reconcile=true}; required for player authority. */
    public static final String PLAYER_RECONCILE_PROPERTY = "apocbr.postgres.playerRelational.mutations.reconcile";
    /** Player live sampling: {@code -Dapocbr.postgres.playerRelational.mutations.enabled=true}; required for player authority. */
    public static final String PLAYER_MUTATIONS_PROPERTY = "apocbr.postgres.playerRelational.mutations.enabled";
    /** Player authority: {@code -Dapocbr.postgres.players.enabled=true}; defaults true. */
    public static final String PLAYER_ENABLED_PROPERTY = "apocbr.postgres.players.enabled";
    /** Player relational authority: {@code -Dapocbr.postgres.playerRelational.enabled=true}; required when player storage is enabled. */
    public static final String PLAYER_RELATIONAL_PROPERTY = "apocbr.postgres.playerRelational.enabled";
    /** Player creation dataset: {@code -Dapocbr.postgres.playerRelational.sourceDatasetId=<uuid>}; defaults to the legacy save-path identity. */
    public static final String PLAYER_DATASET_PROPERTY = "apocbr.postgres.playerRelational.sourceDatasetId";
    /** Player durable journal: {@code -Dapocbr.postgres.playerJournal.directory=<path>}; defaults below the configured PostgreSQL journal. */
    public static final String PLAYER_JOURNAL_PROPERTY = "apocbr.postgres.playerJournal.directory";
    /** Player creation: {@code -Dapocbr.postgres.createdPlayerTimeoutMillis=30000}; range 1000..120000. */
    public static final String PLAYER_CREATION_TIMEOUT_PROPERTY = "apocbr.postgres.createdPlayerTimeoutMillis";

    public static boolean playerEnabled() { return Boolean.parseBoolean(systemProperty(POSTGRES_ENABLED_PROPERTY, "true")) && Boolean.parseBoolean(systemProperty(PLAYER_ENABLED_PROPERTY, "true")); }
    public static boolean playerMutationsEnabled() { return Boolean.parseBoolean(systemProperty(PLAYER_MUTATIONS_PROPERTY, "true")); }
    public static boolean playerRelationalEnabled() { return Boolean.parseBoolean(systemProperty(PLAYER_RELATIONAL_PROPERTY, "true")); }
    public static boolean playerReconcileEnabled() { return Boolean.parseBoolean(systemProperty(PLAYER_RECONCILE_PROPERTY, "true")); }
    public static long playerMutationCacheMiB() { return integerProperty(System.getProperties(), PLAYER_MUTATION_CACHE_PROPERTY, 64); }
    public static long playerSampleMillis() { return integerProperty(System.getProperties(), PLAYER_SAMPLE_PROPERTY, 30000); }
    public static long playerReconcileMillis() { return integerProperty(System.getProperties(), PLAYER_RECONCILE_MILLIS_PROPERTY, 30000); }
    public static int playerCreationTimeoutMillis() { return Math.clamp(integerProperty(System.getProperties(), PLAYER_CREATION_TIMEOUT_PROPERTY, 30000), 1000, 120000); }
    public static int playerLimit(String name, int fallback) {
        String property = switch (name) {
            case "maxGraphMiB" -> PLAYER_GRAPH_MIB_PROPERTY;
            case "maxSnapshotMiB" -> PLAYER_SNAPSHOT_MIB_PROPERTY;
            case "maxSourceMiB" -> PLAYER_SOURCE_MIB_PROPERTY;
            case "queuedMiB" -> PLAYER_QUEUE_MIB_PROPERTY;
            case "maxRows" -> PLAYER_ROWS_PROPERTY;
            case "maxNodes" -> PLAYER_NODES_PROPERTY;
            case "importWriteBudgetMs" -> PLAYER_WRITE_BUDGET_PROPERTY;
            default -> throw new IllegalArgumentException("Unknown player limit");
        };
        return integerProperty(System.getProperties(), property, fallback);
    }

    public static DictionarySettings dictionarySettings() {
        boolean enabled = Boolean.parseBoolean(systemProperty(POSTGRES_ENABLED_PROPERTY, "true"))
            && Boolean.parseBoolean(systemProperty(DICTIONARY_ENABLED_PROPERTY, "true"));
        if (!enabled) return new DictionarySettings(false, 0, null, null, 30);
        int server = integerProperty(System.getProperties(), APOCBR_POSTGRES_SERVER_ID_PROPERTY, 0);
        int timeout = integerProperty(System.getProperties(), DICTIONARY_PUBLICATION_TIMEOUT_PROPERTY, 30);
        if (timeout < 5 || timeout > 300) throw new IllegalArgumentException("Dictionary publication timeout must be 5..300 seconds");
        String save = systemProperty(DICTIONARY_SAVE_KEY_PROPERTY);
        if (save != null && (save.isBlank() || save.length() > 128)) throw new IllegalArgumentException("Dictionary save key must have 1..128 characters");
        String namespace = systemProperty(DICTIONARY_NAMESPACE_PROPERTY);
        return new DictionarySettings(true, server, save,
            namespace == null ? null : java.util.UUID.fromString(namespace), timeout);
    }

    public static PostgresSettings postgresSettings() {
        return postgresSettings(System.getProperties(), System.getenv());
    }

    static PostgresSettings postgresSettings(java.util.Properties properties, Map<String, String> environment) {
        boolean enabled = Boolean.parseBoolean(properties.getProperty(POSTGRES_ENABLED_PROPERTY, "true"));
        if (!enabled) {
            return new PostgresSettings(false, false, null, 8, 5000, 3000);
        }
        String url = environment.get(POSTGRES_URL_ENVIRONMENT);
        if (url == null || url.isBlank()) url = properties.getProperty(POSTGRES_URL_PROPERTY);
        if (url == null || !url.startsWith("jdbc:postgresql://")) {
            if (!properties.containsKey(POSTGRES_ENABLED_PROPERTY)
                && !environment.containsKey(POSTGRES_URL_ENVIRONMENT)) {
                return new PostgresSettings(false, false, null, 8, 5000, 3000);
            }
            throw new IllegalArgumentException("PostgreSQL requires a JDBC PostgreSQL URL");
        }
        int size = integerProperty(properties, POSTGRES_POOL_SIZE_PROPERTY, 8);
        if (size < 1 || size > 32) {
            throw new IllegalArgumentException("PostgreSQL pool size must be between 1 and 32");
        }
        return new PostgresSettings(true,
            Boolean.parseBoolean(properties.getProperty(POSTGRES_ACCOUNTS_ENABLED_PROPERTY, "true")),
            url, size,
            Math.clamp(integerProperty(properties, POSTGRES_LOGIN_WORKFLOW_PROPERTY, 5000), 500, 30000),
            Math.clamp(integerProperty(properties, POSTGRES_LOGIN_NETWORK_PROPERTY, 3000), 250, 30000));
    }

    private static int integerProperty(java.util.Properties properties, String name, int fallback) {
        String value = properties.getProperty(name);
        if (value == null) return fallback;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("Invalid integer setting: " + name);
        }
    }

    public record PostgresSettings(boolean enabled, boolean accountsEnabled, String jdbcUrl,
                                   int poolSize, int loginWorkflowMillis, int loginNetworkMillis) {
        @Override
        public String toString() {
            return "PostgresSettings[enabled=" + enabled + ", accountsEnabled=" + accountsEnabled
                + ", jdbcUrl=<redacted>, poolSize=" + poolSize + "]";
        }
    }

    /** Telemetry endpoint environment override; takes precedence over its corresponding JVM property. */
    public static final String TELEMETRY_ENDPOINT_ENVIRONMENT = "APOCBR_TELEMETRY_ENDPOINT";
    /** Restart endpoint environment fallback, overridden by the corresponding JVM property. */
    public static final String RESTART_URL_ENVIRONMENT = "PZMANAGER_RESTART_URL";

    public static AgentConfiguration load() {
        return load(systemProperty(PROFILE_PROPERTY, "prod"));
    }

    /** Server Lua feature: JVM argument {@code -Dapocbr.bridge.api.enabled=...}; startup setting. */
    public static final String APOCBR_BRIDGE_API_ENABLED_PROPERTY = "apocbr.bridge.api.enabled";

    /** Server Lua feature: JVM argument {@code -Dapocbr.bridge.api.requestIntervalMs=...}; startup setting. */
    public static final String APOCBR_BRIDGE_API_REQUEST_INTERVAL_MS_PROPERTY = "apocbr.bridge.api.requestIntervalMs";

    /** Server Lua feature: JVM argument {@code -Dapocbr.events.enabled=...}; startup setting. */
    public static final String APOCBR_EVENTS_ENABLED_PROPERTY = "apocbr.events.enabled";

    /** Server Lua feature: JVM argument {@code -Dapocbr.events.serverKey=...}; startup setting. */
    public static final String APOCBR_EVENTS_SERVER_KEY_PROPERTY = "apocbr.events.serverKey";

    /** Server Lua feature: JVM argument {@code -Dapocbr.events.pollMillis=...}; startup setting. */
    public static final String APOCBR_EVENTS_POLL_MILLIS_PROPERTY = "apocbr.events.pollMillis";

    /** Server Lua feature: JVM argument {@code -Dapocbr.events.freshMillis=...}; startup setting. */
    public static final String APOCBR_EVENTS_FRESH_MILLIS_PROPERTY = "apocbr.events.freshMillis";

    /** Server Lua feature: JVM argument {@code -Dapocbr.events.displayZone=...}; startup setting. */
    public static final String APOCBR_EVENTS_DISPLAY_ZONE_PROPERTY = "apocbr.events.displayZone";

    /** Server Lua feature: JVM argument {@code -Dapocbr.bridge.endpoint=...}; startup setting. */
    public static final String APOCBR_BRIDGE_ENDPOINT_PROPERTY = "apocbr.bridge.endpoint";

    /** Radio HTTP feature: JVM argument {@code -Dapocbr.bridge.radioServerKey=...}; public event scope. */
    public static final String RADIO_SERVER_KEY_PROPERTY = "apocbr.bridge.radioServerKey";

    /** Server Lua feature: JVM argument {@code -Dapocbr.bridge.connectTimeoutMs=...}; startup setting. */
    public static final String APOCBR_BRIDGE_CONNECT_TIMEOUT_MS_PROPERTY = "apocbr.bridge.connectTimeoutMs";

    /** Server Lua feature: JVM argument {@code -Dapocbr.bridge.requestTimeoutMs=...}; startup setting. */
    public static final String APOCBR_BRIDGE_REQUEST_TIMEOUT_MS_PROPERTY = "apocbr.bridge.requestTimeoutMs";

    /** Server Lua feature: JVM argument {@code -Dapocbr.bridge.requestIntervalMs=...}; startup setting. */
    public static final String APOCBR_BRIDGE_REQUEST_INTERVAL_MS_PROPERTY = "apocbr.bridge.requestIntervalMs";

    /** Server Lua feature: JVM argument {@code -Dapocbr.bridge.logDelivery=...}; startup setting. */
    public static final String APOCBR_BRIDGE_LOG_DELIVERY_PROPERTY = "apocbr.bridge.logDelivery";

    /** Radio HTTP feature: endpoint environment override. */
    public static final String BRIDGE_ENDPOINT_ENVIRONMENT = "APOCBR_BRIDGE_ENDPOINT";

    /** Server Steam login redemption endpoint. Override with {@code -Dapocbr.steamLogin.redeemUrl=...}. */
    public static final String STEAM_LOGIN_REDEEM_URL_PROPERTY = "apocbr.steamLogin.redeemUrl";

    public static String steamLoginRedeemUrl() {
        return systemProperty(STEAM_LOGIN_REDEEM_URL_PROPERTY,
            "https://plataforma.apocalipse.cloud/api/v1/client-menu/auth/redeem");
    }

    public static String apiKey() {
        return systemProperty(API_KEY_PROPERTY, "");
    }
    /** Server Lua subsystem master switch; JVM argument {@code -Dapocbr.lua.enabled=false}. */
    public static final String LUA_ENABLED_PROPERTY = "apocbr.lua.enabled";

    public static boolean luaEnabled() { return Boolean.parseBoolean(systemProperty(LUA_ENABLED_PROPERTY, "true")); }

    /** Client menu API bridge; JVM argument {@code -Dapocbr.clientMenu.enabled=false} disables it. Defaults enabled. */
    public static final String CLIENT_MENU_ENABLED_PROPERTY = "apocbr.clientMenu.enabled";
    /** Client menu profile selection from {@code -Dapocbr.launcher.mods=ModA,ModB}. */
    public static final String LAUNCHER_PROFILE_MODS_PROPERTY = "apocbr.launcher.mods";
    /** Local client menu testing via {@code -Dapocbr.development=true}. Defaults to false. */
    public static final String DEVELOPMENT_MODE_PROPERTY = "apocbr.development";
    /** Client menu quality-of-life: JVM argument {@code -Dapocbr.clientMenu.skipLogos=false} keeps the startup logos. Defaults enabled. */
    public static final String CLIENT_MENU_SKIP_LOGOS_PROPERTY = "apocbr.clientMenu.skipLogos";
    /** Client menu startup: JVM argument {@code -Dapocbr.clientMenu.skipPhotosensitivityWarning=false} restores the warning. Defaults to true. */
    public static final String CLIENT_MENU_SKIP_PHOTOSENSITIVITY_WARNING_PROPERTY = "apocbr.clientMenu.skipPhotosensitivityWarning";
    /** Client menu API base URL; defaults to the auth endpoint and accepts an origin override. */
    public static final String CLIENT_MENU_API_BASE_URL_PROPERTY = "apocbr.clientMenu.apiBaseUrl";

    /** Client startup screen, enabled by default. Disable with {@code -Dapocbr.clientStartupScreen.enabled=false}. */
    public static final String CLIENT_STARTUP_SCREEN_PROPERTY = "apocbr.clientStartupScreen.enabled";
    /** Client startup prototype delay via {@code -Dapocbr.clientStartupScreen.delayMillis=0}, limited to 120 seconds. */
    public static final String CLIENT_STARTUP_DELAY_PROPERTY = "apocbr.clientStartupScreen.delayMillis";

    public static boolean clientStartupScreenEnabled() {
        return Boolean.parseBoolean(systemProperty(CLIENT_STARTUP_SCREEN_PROPERTY, "true"));
    }

    public static long clientStartupDelayMillis() {
        return Math.clamp(longProperty(CLIENT_STARTUP_DELAY_PROPERTY, 0), 0, 120_000);
    }

    /** Experimental Steam peer rendezvous and in-game probe, enabled by default. Use -Dapocbr.steamPeer.enabled=false to disable. */
    public static final String STEAM_PEER_ENABLED_PROPERTY = "apocbr.steamPeer.enabled";

    /** NPC companion: override key-based activation with {@code -Dapocbr.npcCompanion.enabled=true|false}. */
    public static final String NPC_COMPANION_ENABLED = "apocbr.npcCompanion.enabled";
    /** NPC companion: loopback TCP port via {@code -Dapocbr.npcCompanion.port=16272}; zero selects a free port. */
    public static final String NPC_COMPANION_PORT = "apocbr.npcCompanion.port";
    /** NPC companion: optional server-owned spawn tile via {@code -Dapocbr.npcCompanion.spawn=x,y,z}. */
    public static final String NPC_COMPANION_SPAWN = "apocbr.npcCompanion.spawn";
    /** NPC companion: externally provisioned API keys, as a comma-separated list. */
    public static final String NPC_COMPANION_API_KEYS = "APOCBR_NPC_COMPANION_API_KEYS";

    /** NPC companion: comma-separated keyId=username bindings via -Dapocbr.npcCompanion.accounts. */
    public static final String NPC_COMPANION_ACCOUNTS = "apocbr.npcCompanion.accounts";

    public record NpcCompanionSpawn(int x, int y, int z) { }

    public record NpcCompanionSettings(int port, String apiKeys, NpcCompanionSpawn spawn, String accounts) {
        @Override public String toString() { return "NpcCompanionSettings[port=" + port + "]"; }
    }

    public static boolean npcCompanionEnabled() {
        String keys = environmentVariable(NPC_COMPANION_API_KEYS);
        return Boolean.parseBoolean(systemProperty(NPC_COMPANION_ENABLED,
                Boolean.toString(keys != null && !keys.isBlank())));
    }

    public static NpcCompanionSettings npcCompanionSettings() {
        int port;
        try {
            port = Integer.parseInt(systemProperty(NPC_COMPANION_PORT, "16272"));
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException(NPC_COMPANION_PORT + " must be a TCP port");
        }
        if (port < 0 || port > 65535) throw new IllegalArgumentException(NPC_COMPANION_PORT + " must be a TCP port");
        String keys = environmentVariable(NPC_COMPANION_API_KEYS);
        if (keys == null || keys.isBlank()) throw new IllegalArgumentException("Set " + NPC_COMPANION_API_KEYS);
        return new NpcCompanionSettings(port, keys, npcCompanionSpawn(), systemProperty(NPC_COMPANION_ACCOUNTS, ""));
    }

    private static NpcCompanionSpawn npcCompanionSpawn() {
        String value = systemProperty(NPC_COMPANION_SPAWN);
        if (value == null || value.isBlank()) return null;
        String[] coordinates = value.split(",", -1);
        if (coordinates.length == 3) {
            try {
                int x = Integer.parseInt(coordinates[0].strip());
                int y = Integer.parseInt(coordinates[1].strip());
                int z = Integer.parseInt(coordinates[2].strip());
                if (x >= 0 && x < 1_000_000 && y >= 0 && y < 1_000_000 && z >= -32 && z <= 31) {
                    return new NpcCompanionSpawn(x, y, z);
                }
            } catch (NumberFormatException ignored) {
                // Report the property without reflecting its value.
            }
        }
        throw new IllegalArgumentException(NPC_COMPANION_SPAWN + " requires valid x,y,z tile coordinates");
    }

    /** Java events: use -Dapocbr.javaEvents.enabled=false to disable native event hooks. */
    public static final String JAVA_EVENTS_ENABLED_PROPERTY = "apocbr.javaEvents.enabled";

    public static boolean javaEventsEnabled() {
        return booleanProperty(JAVA_EVENTS_ENABLED_PROPERTY);
    }

    /** Optionally restricts stream invitations to this server. Use -Dapocbr.steamPeer.streamServerId=<SteamID64>. */
    public static final String STEAM_PEER_STREAM_SERVER_ID_PROPERTY = "apocbr.steamPeer.streamServerId";

    public static long steamPeerStreamServerId() {
        try { return Long.parseUnsignedLong(System.getProperty(STEAM_PEER_STREAM_SERVER_ID_PROPERTY, "")); }
        catch (NumberFormatException invalid) { return 0; }
    }

    public static boolean steamPeerEnabled() {
        return Boolean.parseBoolean(System.getProperty(STEAM_PEER_ENABLED_PROPERTY, "true"));
    }

    public static boolean clientMenuEnabled() {
        return Boolean.parseBoolean(systemProperty(CLIENT_MENU_ENABLED_PROPERTY, "true"));
    }

    public static boolean customClientMenuEnabled() {
        String profileMods = systemProperty(LAUNCHER_PROFILE_MODS_PROPERTY);
        if (profileMods == null) return true;
        for (String id : profileMods.split(",")) {
            if ("APOCALISEBR_PACK".equals(id.strip())) return true;
        }
        return false;
    }

    public static boolean developmentMode() {
        return Boolean.parseBoolean(systemProperty(DEVELOPMENT_MODE_PROPERTY, "false"));
    }

    public static boolean clientMenuSkipLogos() {
        return Boolean.parseBoolean(systemProperty(CLIENT_MENU_SKIP_LOGOS_PROPERTY, "true"));
    }

    public static boolean clientMenuSkipPhotosensitivityWarning() {
        return Boolean.parseBoolean(systemProperty(CLIENT_MENU_SKIP_PHOTOSENSITIVITY_WARNING_PROPERTY, "true"));
    }

    public static String clientMenuApiBaseUrl() {
        return systemProperty(CLIENT_MENU_API_BASE_URL_PROPERTY,
            "https://plataforma.apocalipse.cloud/api/v1/client-menu/auth");
    }

    public static long longProperty(String name, long fallback) {
        String value = systemProperty(name);
        if (value == null) return fallback;
        try { return Long.parseLong(value); }
        catch (NumberFormatException failure) { throw new IllegalArgumentException("Invalid integer setting: " + name); }
    }

    /** Server Lua feature: JVM argument {@code -Dapocbr.postgres.loginHistory.journalDirectory=...}; startup setting. */
    public static final String APOCBR_POSTGRES_LOGIN_HISTORY_JOURNAL_DIRECTORY_PROPERTY = "apocbr.postgres.loginHistory.journalDirectory";

    /** Shared Lua/dictionary identity: {@code -Dapocbr.postgres.serverId=...}; registered positive player_rel.server.id. */
    public static final String APOCBR_POSTGRES_SERVER_ID_PROPERTY = "apocbr.postgres.serverId";

    /** Server Lua feature: JVM argument {@code -Dapocbr.postgres.loginHistory.enabled=...}; startup setting. */
    public static final String APOCBR_POSTGRES_LOGIN_HISTORY_ENABLED_PROPERTY = "apocbr.postgres.loginHistory.enabled";

    /** Server Lua feature: JVM argument {@code -Dapocbr.bridge.enabled=...}; startup setting. */
    public static final String APOCBR_BRIDGE_ENABLED_PROPERTY = "apocbr.bridge.enabled";

    /** Server Lua feature: JVM argument {@code -Dapocbr.bridge.captureOnly=...}; startup setting. */
    public static final String APOCBR_BRIDGE_CAPTURE_ONLY_PROPERTY = "apocbr.bridge.captureOnly";

    /** Account workers: JVM argument {@code -Dapocbr.postgres.async.enabled=false}; defaults true with account hooks. */
    public static final String ASYNC_ACCOUNTS_ENABLED_PROPERTY="apocbr.postgres.async.enabled";
    public static boolean asyncAccountsEnabled() {
        return Boolean.parseBoolean(systemProperty(POSTGRES_ENABLED_PROPERTY,"true"))
            && Boolean.parseBoolean(systemProperty(POSTGRES_ACCOUNTS_ENABLED_PROPERTY,"true"))
            && Boolean.parseBoolean(systemProperty(ASYNC_ACCOUNTS_ENABLED_PROPERTY,"true"));
    }
    public static String systemProperty(String name) {
        return System.getProperty(name);
    }

    public static String systemProperty(String name, String defaultValue) {
        return System.getProperty(name, defaultValue);
    }

    public static String environmentVariable(String name) {
        return System.getenv(name);
    }

    public static String environmentOrProperty(String propertyName, String environmentName) {
        String value = environmentVariable(environmentName);
        return value == null || value.isBlank() ? systemProperty(propertyName) : value;
    }

    static AgentConfiguration load(String requestedProfile) {
        String profile = requestedProfile == null ? "" : requestedProfile.trim();
        if (!"prod".equals(profile) && !"local".equals(profile)) {
            throw new IllegalArgumentException("Unsupported ApocBR profile: " + profile);
        }

        Map<?, ?> baseline = loadDocument("application.yaml");
        Map<?, ?> local = "local".equals(profile) ? loadDocument("application-local.yaml") : Map.of();

        return new AgentConfiguration(
            profile,
            endpoint(local, baseline, "telemetry", "base-url", "/api/v1/telemetry"),
            endpoint(local, baseline, "restart", "base-url", "/api/server/mod-update/restart"),
            booleanSetting(local, baseline, "restart", "enabled")
        );
    }

    private static URI endpoint(Map<?, ?> override, Map<?, ?> baseline, String section, String name, String path) {
        return URI.create(setting(override, baseline, section, name)).resolve(path);
    }

    private static String setting(Map<?, ?> override, Map<?, ?> baseline, String section, String name) {
        Object value = nested(override, section, name);
        if (value == null) {
            value = nested(baseline, section, name);
        }
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalStateException("Missing configuration value: apocbr." + section + "." + name);
        }
        return text;
    }

    private static boolean booleanSetting(Map<?, ?> override, Map<?, ?> baseline, String section, String name) {
        Object value = nested(override, section, name);
        if (value == null) {
            value = nested(baseline, section, name);
        }
        if (!(value instanceof Boolean result)) {
            throw new IllegalStateException("Missing or invalid configuration value: apocbr." + section + "." + name);
        }
        return result;
    }

    private static Object nested(Map<?, ?> root, String section, String name) {
        Object apocbr = root.get("apocbr");
        if (!(apocbr instanceof Map<?, ?> apocbrValues)) {
            return null;
        }
        Object sectionValue = apocbrValues.get(section);
        if (!(sectionValue instanceof Map<?, ?> sectionValues)) {
            return null;
        }
        return sectionValues.get(name);
    }

    private static Map<?, ?> loadDocument(String resourceName) {
        try (InputStream input = AgentConfiguration.class.getClassLoader().getResourceAsStream(resourceName)) {
            if (input == null) {
                throw new IllegalStateException("Missing configuration resource: " + resourceName);
            }
            Object value = new Yaml(new SafeConstructor(new LoaderOptions())).load(input);
            if (!(value instanceof Map<?, ?> values)) {
                throw new IllegalStateException("Invalid configuration resource: " + resourceName);
            }
            return values;
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Unable to read configuration resource: " + resourceName, failure);
        }
    }
}
