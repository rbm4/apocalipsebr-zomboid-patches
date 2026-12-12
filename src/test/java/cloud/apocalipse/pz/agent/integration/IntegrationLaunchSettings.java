package cloud.apocalipse.pz.agent.integration;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.experimental.worldsimulation.WorldSimulation;
import cloud.apocalipse.pz.agent.integration.probe.RoomRegistrationProbe;
import cloud.apocalipse.pz.agent.integration.probe.NpcSeatingProbe;
import cloud.apocalipse.pz.agent.integration.probe.NpcZombieSimulationProbe;
import cloud.apocalipse.pz.agent.integration.probe.NpcStairsProbe;
import cloud.apocalipse.pz.agent.integration.probe.NpcHumanStrideProbe;
import cloud.apocalipse.pz.agent.integration.probe.NpcIndoorRoutineProbe;
import cloud.apocalipse.pz.agent.integration.probe.PlayerCaptureProbe;
import cloud.apocalipse.pz.agent.integration.probe.StreamingWorkload;
import cloud.apocalipse.pz.agent.integration.probe.ChunkDownloadBurst;
import cloud.apocalipse.pz.agent.integration.probe.HookProbe;
import cloud.apocalipse.pz.agent.integration.probe.MovingObjectLoad;
import cloud.apocalipse.pz.agent.integration.probe.EntityAllocations;
import cloud.apocalipse.pz.agent.integration.probe.UnloadBreakdownProbe;
import cloud.apocalipse.pz.agent.integration.probe.UnloadSamplingProbe;
import cloud.apocalipse.pz.agent.integration.probe.BucketUnloadProbe;
import cloud.apocalipse.pz.agent.integration.probe.ChunkLifecycleProbe;
import cloud.apocalipse.pz.agent.integration.probe.CellIntegrationProbe;
import cloud.apocalipse.pz.agent.integration.probe.IntegrationWorkProbe;
import cloud.apocalipse.pz.agent.integration.probe.PerimeterComparisonProbe;
import cloud.apocalipse.pz.agent.integration.probe.GeneratorCoverageProbe;
import cloud.apocalipse.pz.agent.integration.probe.ObjectRegistrationComparisonProbe;
import cloud.apocalipse.pz.agent.integration.probe.TraversalDetailProbe;
import cloud.apocalipse.pz.agent.integration.probe.ChunkAllocationProbe;
import cloud.apocalipse.pz.agent.integration.probe.VehicleCadenceProbe;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Explicit task configuration forwarding; plain integration runs retain isolated defaults. */
final class IntegrationLaunchSettings {
    static final String TASK_CONFIGURATION = "pz.it.useTaskConfiguration";

    private IntegrationLaunchSettings() { }

    static Map<String, String> properties(Properties runner, Path run, String localEndpoint) {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put(HookProbe.VERIFY_STARTUP_HOOKS, Boolean.toString(HookProbe.verifiesStartupHooks(runner)));
        boolean streaming = Boolean.parseBoolean(runner.getProperty("pz.it.streaming", "false"));
        boolean moving = Boolean.parseBoolean(runner.getProperty("pz.it.movingObjects", "false"));
        if (Boolean.parseBoolean(runner.getProperty(ChunkDownloadBurst.PROPERTY))) {
            if (!streaming || !"players30".equals(runner.getProperty(StreamingWorkload.PROFILE)) || moving
                    || Boolean.parseBoolean(runner.getProperty(MovingObjectLoad.PROPERTY))
                    || runner.getProperty("pz.it.streamingBaseline") != null) {
                throw new IllegalArgumentException("Chunk download burst requires its own players30 streaming run");
            }
            settings.put(ChunkDownloadBurst.PROPERTY, "true");
        }
        if (Boolean.parseBoolean(runner.getProperty(MovingObjectLoad.PROPERTY))) {
            if (!streaming || !"players30".equals(runner.getProperty(StreamingWorkload.PROFILE)) || moving
                    || runner.getProperty("pz.it.streamingBaseline") != null) {
                throw new IllegalArgumentException("Moving-object load requires its own players30 streaming run");
            }
            MovingObjectLoad.Settings.from(runner).forward(settings);
            if (Boolean.parseBoolean(runner.getProperty(EntityAllocations.PROPERTY))) {
                settings.put(EntityAllocations.PROPERTY, "true");
            }
            settings.put(AgentConfiguration.MOVING_OBJECT_TELEMETRY_PROPERTY, "true");
        }
        if (Boolean.parseBoolean(runner.getProperty(WorldSimulation.PROPERTY))) {
            if (!streaming || !"vehicles72".equals(runner.getProperty(StreamingWorkload.PROFILE))
                    || Boolean.parseBoolean(runner.getProperty(VehicleCadenceProbe.COMPARE_PROPERTY))
                    || Boolean.parseBoolean(runner.getProperty(ChunkLifecycleProbe.COMPARE_PROPERTY))) {
                throw new IllegalArgumentException("Experimental world simulation requires its own vehicles72 streaming run");
            }
            settings.put(WorldSimulation.PROPERTY, "true");
        }
        if (Boolean.parseBoolean(runner.getProperty(ChunkLifecycleProbe.COMPARE_PROPERTY))
                && (!streaming || !"vehicles72".equals(runner.getProperty(StreamingWorkload.PROFILE)))) {
            throw new IllegalArgumentException("Chunk comparison requires streaming and the vehicles72 profile");
        }
        if (moving && runner.getProperty("pz.it.streamingBaseline") != null) {
            throw new IllegalArgumentException("The one-cycle moving-object scenario has no warm streaming baseline");
        }
        if (Boolean.parseBoolean(runner.getProperty(UnloadBreakdownProbe.PROPERTY))) {
            if (!streaming) throw new IllegalArgumentException("Unload breakdown requires the streaming fixture");
            settings.put(UnloadBreakdownProbe.PROPERTY, "true");
        }
        boolean sampleUnload = Boolean.parseBoolean(runner.getProperty(UnloadSamplingProbe.PROPERTY));
        boolean countSearches = Boolean.parseBoolean(runner.getProperty(UnloadSamplingProbe.SEARCH_PROPERTY));
        if (sampleUnload) {
            if (!streaming) throw new IllegalArgumentException("Unload sampling requires the streaming fixture");
            settings.put(UnloadSamplingProbe.PROPERTY, "true");
        }
        if (countSearches) {
            if (!sampleUnload) throw new IllegalArgumentException("Native search accounting requires unload sampling");
            settings.put(UnloadSamplingProbe.SEARCH_PROPERTY, "true");
        }
        if (Boolean.parseBoolean(runner.getProperty(BucketUnloadProbe.PROPERTY))) {
            if (!sampleUnload || !countSearches || !Boolean.parseBoolean(
                    runner.getProperty(AgentConfiguration.ENTITY_SIMULATION_OPTIMIZATION, "true"))) {
                throw new IllegalArgumentException("Bucket profiling requires unload sampling, native search counting and entity simulation hooks");
            }
            settings.put(BucketUnloadProbe.PROPERTY, "true");
        }
        if (moving && !streaming) {
            throw new IllegalArgumentException("The moving-object scenario requires -Dpz.it.streaming=true");
        }
        boolean configured = Boolean.parseBoolean(runner.getProperty(TASK_CONFIGURATION, "false"));
        boolean npcStairs=Boolean.parseBoolean(runner.getProperty(NpcStairsProbe.PROPERTY));
        boolean humanStride=Boolean.parseBoolean(runner.getProperty(NpcHumanStrideProbe.PROPERTY));
        boolean indoorRoutine=Boolean.parseBoolean(runner.getProperty(NpcIndoorRoutineProbe.PROPERTY));
        if (npcStairs || indoorRoutine || humanStride) {
            if (configured || streaming) throw new IllegalArgumentException("NPC movement scenarios require an isolated server");
            if (npcStairs) settings.put(NpcStairsProbe.PROPERTY,"true");
            if (humanStride) settings.put(NpcHumanStrideProbe.PROPERTY,"true");
            if (indoorRoutine) settings.put(NpcIndoorRoutineProbe.PROPERTY,"true");
            settings.put(AgentConfiguration.NPC_ENABLED_PROPERTY,"true");
            settings.put(AgentConfiguration.NPC_ACTORS_ENABLED_PROPERTY,"true");
            settings.put(AgentConfiguration.NPC_ARG_APOCBR_NPC_PERSISTENCE_ENABLED,"false");
            settings.put(AgentConfiguration.NPC_ARG_APOCBR_NPC_LOGLEVEL,runner.getProperty(AgentConfiguration.NPC_ARG_APOCBR_NPC_LOGLEVEL,"ERROR"));
        }
        if (Boolean.parseBoolean(runner.getProperty(NpcZombieSimulationProbe.PROPERTY))) {
            if (configured || streaming) throw new IllegalArgumentException("NPC zombie simulation requires an isolated server");
            settings.put(NpcZombieSimulationProbe.PROPERTY, "true");
            settings.put(NpcZombieSimulationProbe.SPRINT, runner.getProperty(NpcZombieSimulationProbe.SPRINT,"false"));
            settings.put(AgentConfiguration.NPC_ENABLED_PROPERTY, "true");
            settings.put(AgentConfiguration.NPC_ACTORS_ENABLED_PROPERTY, "true");
            settings.put(AgentConfiguration.NPC_NATIVE_ZOMBIE_SIMULATION, "true");
            settings.put(AgentConfiguration.NPC_ARG_APOCBR_NPC_LOGLEVEL, runner.getProperty(AgentConfiguration.NPC_ARG_APOCBR_NPC_LOGLEVEL,"ERROR"));
            settings.put(AgentConfiguration.NPC_ARG_APOCBR_NPC_PERSISTENCE_ENABLED, "false");
        }
        boolean lifestyleGetUp = runner.getProperty(NpcSeatingProbe.LIFESTYLE_MOD_PROPERTY) != null;
        if ((lifestyleGetUp || runner.getProperty(NpcSeatingProbe.SIMON_MOD_PROPERTY) != null)
            && !Boolean.parseBoolean(runner.getProperty(NpcSeatingProbe.PROPERTY))) {
            throw new IllegalArgumentException("NPC seating mods require -D" + NpcSeatingProbe.PROPERTY + "=true");
        }
        if (Boolean.parseBoolean(runner.getProperty(NpcSeatingProbe.PROPERTY))) {
            if (configured || streaming) throw new IllegalArgumentException("NPC seating requires an isolated server without a competing streaming workload");
            settings.put(NpcSeatingProbe.PROPERTY, "true");
            if (lifestyleGetUp) settings.put(NpcSeatingProbe.LIFESTYLE_PROBE_PROPERTY, "true");
            settings.put(AgentConfiguration.NPC_ENABLED_PROPERTY, "true");
            settings.put(AgentConfiguration.NPC_ACTORS_ENABLED_PROPERTY, "true");
            settings.put(AgentConfiguration.NPC_ARG_APOCBR_NPC_PERSISTENCE_ENABLED, "false");
            String seatingDebug = runner.getProperty(AgentConfiguration.NPC_SEATING_DEBUG_PROPERTY);
            if (seatingDebug != null) settings.put(AgentConfiguration.NPC_SEATING_DEBUG_PROPERTY, seatingDebug);
        }
        if (Boolean.parseBoolean(runner.getProperty(PlayerCaptureProbe.PROPERTY))) {
            if (configured) throw new IllegalArgumentException("Player capture measurement requires the isolated server fixture");
            settings.put(PlayerCaptureProbe.PROPERTY, "true");
        }
        if (Boolean.parseBoolean(runner.getProperty(PlayerCaptureProbe.ALLOCATION_PROPERTY))) {
            if (configured || streaming || settings.containsKey(PlayerCaptureProbe.PROPERTY)
                    || Boolean.parseBoolean(runner.getProperty(RoomRegistrationProbe.PROPERTY))
                    || runner.getProperty("pz.it.steamPeerWorkshop") != null) {
                throw new IllegalArgumentException("Player allocation requires a dedicated isolated run");
            }
            settings.put(PlayerCaptureProbe.ALLOCATION_PROPERTY, "true");
        }
        if (Boolean.parseBoolean(runner.getProperty(RoomRegistrationProbe.PROPERTY))) {
            if (configured || streaming) throw new IllegalArgumentException("Room registration requires its own isolated run");
            settings.put(RoomRegistrationProbe.PROPERTY, "true");
            settings.put(AgentConfiguration.SCOPED_ROOM_COMMIT,
                runner.getProperty(AgentConfiguration.SCOPED_ROOM_COMMIT, "false"));
            settings.put(AgentConfiguration.ROOM_ID_VALIDATION_OPTIMIZATION,
                runner.getProperty(AgentConfiguration.ROOM_ID_VALIDATION_OPTIMIZATION, "false"));
        }
        if (streaming && configured) {
            throw new IllegalArgumentException("The streaming scenario requires the isolated server fixture");
        }
        settings.put(AgentConfiguration.PROFILE_PROPERTY, "local");
        settings.put(AgentConfiguration.POSTGRES_ENABLED_PROPERTY, "false");
        settings.put(AgentConfiguration.RESTART_ENABLED_PROPERTY, "false");
        if (configured) {
            runner.stringPropertyNames().stream().filter(key -> key.startsWith("apocbr.")).sorted()
                .forEach(key -> settings.put(key, runner.getProperty(key)));
        } else {
            settings.put(AgentConfiguration.TELEMETRY_ENDPOINT_PROPERTY, localEndpoint + "/api/v1/telemetry");
            settings.put(AgentConfiguration.API_KEY_PROPERTY, "integration-only");
            settings.put(AgentConfiguration.APOCBR_BRIDGE_API_ENABLED_PROPERTY, "false");
            settings.put(AgentConfiguration.RESTART_URL_PROPERTY, localEndpoint + "/restart");
        }
        if (streaming) {
            var workload = StreamingWorkload.from(runner);
            boolean chunkAllocation = Boolean.parseBoolean(runner.getProperty(ChunkAllocationProbe.PROPERTY));
            if (chunkAllocation) {
                settings.put(ChunkAllocationProbe.PROPERTY, "true");
                settings.put(CellIntegrationProbe.PROFILE_PROPERTY, "true");
            }
            String perimeterMode = runner.getProperty(PerimeterComparisonProbe.PROPERTY);
            if (perimeterMode != null) {
                var mode = PerimeterComparisonProbe.mode(perimeterMode);
                if (mode != PerimeterComparisonProbe.Mode.VANILLA
                        && (runner.getProperty(PerimeterComparisonProbe.SEED_PROPERTY) == null
                        || runner.getProperty("pz.it.streamingBaseline") == null)) {
                    throw new IllegalArgumentException("Perimeter candidates need a shared seed and the VANILLA baseline");
                }
                settings.put(PerimeterComparisonProbe.PROPERTY, mode.name());
                settings.put(AgentConfiguration.CELL_PERIMETER_OPTIMIZATION,
                    Boolean.toString(mode == PerimeterComparisonProbe.Mode.PRODUCTION));
            }
            var generatorMode = GeneratorCoverageProbe.mode(runner.getProperty(GeneratorCoverageProbe.PROPERTY));
            if (generatorMode != null) {
                if (moving || perimeterMode != null || !"smoke".equals(runner.getProperty(StreamingWorkload.PROFILE, "smoke"))) {
                    throw new IllegalArgumentException("Generator comparison uses the smoke workload and default perimeter");
                }
                if (generatorMode == GeneratorCoverageProbe.Mode.LAZY && runner.getProperty("pz.it.streamingBaseline") == null) {
                    throw new IllegalArgumentException("LAZY generator coverage needs a matched VANILLA baseline");
                }
                settings.put(GeneratorCoverageProbe.PROPERTY, generatorMode.name());
            }
            var registrationMode = ObjectRegistrationComparisonProbe.mode(
                runner.getProperty(ObjectRegistrationComparisonProbe.PROPERTY));
            if (registrationMode != null) {
                if (moving || perimeterMode != null || generatorMode != null
                        || !"smoke".equals(runner.getProperty(StreamingWorkload.PROFILE, "smoke"))
                        || runner.getProperty(PerimeterComparisonProbe.SEED_PROPERTY) == null) {
                    throw new IllegalArgumentException("Registration comparison needs the seeded smoke workload");
                }
                if (registrationMode != ObjectRegistrationComparisonProbe.Mode.VANILLA
                        && runner.getProperty("pz.it.streamingBaseline") == null) {
                    throw new IllegalArgumentException("Registration candidates need the matched VANILLA baseline");
                }
                settings.put(ObjectRegistrationComparisonProbe.PROPERTY, registrationMode.name());
                settings.put(CellIntegrationProbe.PROFILE_PROPERTY, "true");
                settings.put(ChunkLifecycleProbe.PROFILE_PROPERTY, "true");
                if (Boolean.parseBoolean(runner.getProperty(ObjectRegistrationComparisonProbe.DETAIL_PROPERTY))
                        || Boolean.parseBoolean(runner.getProperty(IntegrationWorkProbe.PROPERTY))) {
                    settings.put(ObjectRegistrationComparisonProbe.DETAIL_PROPERTY, "true");
                    settings.put(IntegrationWorkProbe.PROPERTY, "true");
                }
            }
            if ((chunkAllocation || generatorMode != null || perimeterMode != null || registrationMode != null)
                    && runner.getProperty(PerimeterComparisonProbe.SEED_PROPERTY) != null) {
                settings.put(PerimeterComparisonProbe.SEED_PROPERTY, "true");
            }
            if (generatorMode != null || perimeterMode != null
                    || Boolean.parseBoolean(runner.getProperty(IntegrationWorkProbe.PROPERTY))) {
                settings.put(IntegrationWorkProbe.PROPERTY, "true");
                settings.put(CellIntegrationProbe.PROFILE_PROPERTY, "true");
                settings.put(ChunkLifecycleProbe.PROFILE_PROPERTY, "true");
            }
            for (String key : List.of(AgentConfiguration.CELL_PERIMETER_OPTIMIZATION,
                    AgentConfiguration.CELL_PERIMETER_PAIR_REUSE)) {
                String value = runner.getProperty(key);
                if (value != null) settings.putIfAbsent(key, value);
            }
            boolean skipTraversalLua = Boolean.parseBoolean(runner.getProperty(TraversalDetailProbe.SKIP_LUA_PROPERTY));
            if (skipTraversalLua) settings.put(TraversalDetailProbe.SKIP_LUA_PROPERTY, "true");
            if (skipTraversalLua || Boolean.parseBoolean(runner.getProperty(TraversalDetailProbe.PROPERTY))) {
                settings.put(TraversalDetailProbe.PROPERTY, "true");
                settings.put(CellIntegrationProbe.PROFILE_PROPERTY, "true");
                settings.put(ChunkLifecycleProbe.PROFILE_PROPERTY, "true");
            }
            for (String property : new String[] {CellIntegrationProbe.PROFILE_PROPERTY, CellIntegrationProbe.CHECK_PROPERTY}) {
                if (Boolean.parseBoolean(runner.getProperty(property))) settings.put(property, "true");
            }
            if (workload.chunkComparison()) {
                if (Boolean.parseBoolean(runner.getProperty(VehicleCadenceProbe.COMPARE_PROPERTY))
                        || runner.getProperty("pz.it.streamingBaseline") != null
                        || !Boolean.parseBoolean(runner.getProperty(AgentConfiguration.CHUNK_CONTAINER_OPTIMIZATION, "true"))
                        || !Boolean.parseBoolean(runner.getProperty(AgentConfiguration.CHUNK_ADJACENCY_OPTIMIZATION, "true"))) {
                    throw new IllegalArgumentException("Chunk comparison requires both hooks and its own paired workload");
                }
                settings.put(ChunkLifecycleProbe.COMPARE_PROPERTY, "true");
            }
            if (workload.chunkComparison() || Boolean.parseBoolean(runner.getProperty(ChunkLifecycleProbe.PROFILE_PROPERTY))) {
                settings.put(ChunkLifecycleProbe.PROFILE_PROPERTY, "true");
            }
            if (Boolean.parseBoolean(runner.getProperty(VehicleCadenceProbe.COMPARE_PROPERTY))) {
                if (!workload.vehicleStress() || !Boolean.parseBoolean(
                        runner.getProperty(AgentConfiguration.PARKED_VEHICLE_OPTIMIZATION, "true"))) {
                    throw new IllegalArgumentException("The parked cadence comparison requires vehicles72 and the parked vehicle hook");
                }
                settings.put(VehicleCadenceProbe.COMPARE_PROPERTY, "true");
            }
            if (workload.vehicleStress()) {
                if (moving) throw new IllegalArgumentException("vehicles72 measures natural vehicle work without a synthetic spike");
                settings.put(StreamingWorkload.VEHICLE_SEED, Long.toString(workload.vehicleSeed()));
                settings.put(AgentConfiguration.MOVING_OBJECT_TELEMETRY_PROPERTY, "true");
            }
            settings.put("pz.it.streaming", "true");
            if (moving) {
                settings.put("pz.it.movingObjects", "true");
                settings.put(AgentConfiguration.MOVING_OBJECT_TELEMETRY_PROPERTY, "true");
            }
            settings.put(StreamingWorkload.PROFILE, runner.getProperty(StreamingWorkload.PROFILE, "smoke"));
            runner.stringPropertyNames().stream().filter(IntegrationLaunchSettings::isOptimizationSwitch).sorted()
                .forEach(key -> {
                    String value = runner.getProperty(key);
                    if (!value.equals("true") && !value.equals("false")) {
                        throw new IllegalArgumentException("Expected true or false for " + key);
                    }
                    settings.put(key, value);
                });
        }
        ChunkMigrationFixture.configure(runner, settings, streaming, configured);
        // Journal/replay state is owned by this run even when task service settings are reused.
        settings.put(AgentConfiguration.POSTGRES_JOURNAL_DIRECTORY_PROPERTY, run.resolve("journal").toString());
        return settings;
    }

    static boolean isOptimizationSwitch(String key) {
        return key.matches("apocbr\\.optimization\\.[A-Za-z][A-Za-z0-9]*\\.enabled");
    }

    static void configureEnvironment(Map<String, String> child, Map<String, String> runner, Properties properties) {
        child.keySet().removeIf(key -> {
            String upper = key.toUpperCase(java.util.Locale.ROOT);
            return upper.startsWith("APOCBR_") || upper.startsWith("PZMANAGER_")
                || java.util.List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH").contains(upper);
        });
        if (Boolean.parseBoolean(properties.getProperty(TASK_CONFIGURATION, "false"))) {
            for (String key : java.util.List.of(AgentConfiguration.POSTGRES_URL_ENVIRONMENT,
                    AgentConfiguration.TELEMETRY_ENDPOINT_ENVIRONMENT, AgentConfiguration.RESTART_URL_ENVIRONMENT,
                    AgentConfiguration.BRIDGE_ENDPOINT_ENVIRONMENT)) {
                if (runner.containsKey(key)) child.put(key, runner.get(key));
            }
        }
    }
}
