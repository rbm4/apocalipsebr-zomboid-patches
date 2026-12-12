package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.features.postgres.player.PlayerCaptureAllocation;
import cloud.apocalipse.pz.agent.integration.ServerAssertion;
import cloud.apocalipse.pz.agent.integration.ServerTestContext;
import cloud.apocalipse.pz.agent.integration.probe.PlayerCaptureProbe;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import static cloud.apocalipse.pz.agent.features.postgres.player.PlayerCaptureAllocation.*;
import static org.junit.jupiter.api.Assertions.*;

/** Verifies child evidence and exports JFR data aligned to the actual window intervals. */
public final class PlayerAllocationAssertion implements ServerAssertion {
    private static final String ALLOCATION = "jdk.ObjectAllocationSample";
    private static final String PAUSE = "jdk.GCPhasePause";
    private static final String HEAP = "jdk.GCHeapSummary";

    @Override public String name() { return "Player allocation under sustained capture and isolated idle"; }

    @Override public void verify(ServerTestContext server) throws Exception {
        PlayerCaptureMeasurementAssertion.runProbe(server, PlayerCaptureProbe.ALLOCATION, PlayerCaptureProbe.ALLOCATION_PROPERTY);
        Path directory = server.directory();
        Path recording = directory.resolve(JFR);
        var windows = readWindows(recording);
        verifyStages(directory, windows);
        assertEquals(List.of("graphParity=all rows match after one exact item.condition update",
            "unchanged=0 SQL batches", "rollback=condition unchanged", "retry=1 committed SQL batch",
            "unchangedAfterCommit=0 SQL batches"), Files.readAllLines(directory.resolve(DIRECT_EVIDENCE)));
        readProfile(recording, windows);
        writeReports(directory, windows);
        for (String lane : List.of("server", "worker")) {
            assertTrue(windows.stream().filter(window -> window.captures > 0)
                .anyMatch(window -> window.samples.keySet().stream().anyMatch(site -> site.lane.equals(lane))),
                "Missing allocation samples on the " + lane + " lane");
        }
        System.out.println("[Server-IT] Player allocation measurements: " + directory);
    }

    private static List<WindowEvidence> readWindows(Path recording) throws IOException {
        var windows = new ArrayList<WindowEvidence>();
        try (var input = new RecordingFile(recording)) {
            while (input.hasMoreEvents()) {
                var event = input.readEvent();
                if (event.getEventType().getName().equals(PlayerCaptureAllocation.EVENT)) {
                    windows.add(new WindowEvidence(event));
                }
            }
        }
        windows.sort(Comparator.comparing(window -> window.start));
        var expected = new ArrayList<String>();
        for (int i = 0; i <= PAIRS; i++) expected.addAll(List.of("idle", "apples", DIRECT));
        expected.addAll(List.of("apples-250", "nested-mixed", "lua-small", "opaque"));
        assertEquals(expected, windows.stream().map(window -> window.name).toList());
        for (int i = 0; i < windows.size(); i++) {
            var w = windows.get(i);
            assertEquals(i + 1, w.ordinal);
            assertEquals(i < 3, w.warmup);
            assertTrue(w.end.isAfter(w.start) && w.elapsed >= WINDOW.toNanos());
            assertTrue(i == 0 || !w.start.isBefore(windows.get(i - 1).end));
            assertTrue(w.serverId > 0 && w.workerId > 0 && w.serverId != w.workerId);
            assertTrue(w.processBytes > 0 && w.serverBytes > 0 && w.workerBytes >= 0);
            assertTrue(w.ticks > 1, "Vanilla ticks must continue during the window");
            if (w.name.equals("idle")) {
                assertEquals(0, w.captures);
                assertEquals(0, w.workerBytes);
            } else {
                assertTrue(w.captures >= 2 && w.workerBytes > 0, "Expected unchanged and edited captures in " + w.name);
            }
            assertEquals(w.captures / 2, w.edits);
            assertEquals(w.edits, w.changedRows);
            assertEquals(w.name.equals("idle") || w.name.equals("apples") || w.name.equals(DIRECT) ? 2000 : 250, w.items);
            assertEquals(w.name.equals("nested-mixed") ? 3 : 1, w.containers);
            assertEquals(w.name.equals("nested-mixed") ? 4 : 1, w.itemTypes);
            assertEquals(w.name.equals("lua-small") ? 1024 : 0, w.luaEntries);
            assertEquals(w.name.equals("lua-small"), w.luaTextChars > 0);
            assertEquals(w.name.equals("opaque") ? 262144 : 0, w.opaqueBytes);
        }
        return windows;
    }

    private static void verifyStages(Path directory, List<WindowEvidence> windows) throws IOException {
        var lines = Files.readAllLines(directory.resolve(STAGES));
        assertFalse(lines.isEmpty());
        assertEquals(STAGES_HEADER, lines.getFirst());
        int lineIndex = 1;
        for (var w : windows) {
            long rows = 0;
            long captureBytes = 0;
            long workerBytes = 0;
            for (int capture = 1; capture <= w.captures; capture++) {
                assertTrue(lineIndex < lines.size(), "Missing stage sample for window " + w.ordinal);
                var fields = lines.get(lineIndex++).split(",", -1);
                assertEquals(19, fields.length);
                assertEquals(w.ordinal, Integer.parseInt(fields[0]));
                assertEquals(w.name, fields[1]);
                assertEquals(capture, Integer.parseInt(fields[2]));
                assertEquals(Boolean.toString(capture % 2 == 0), fields[3]);
                assertEquals(w.items, Integer.parseInt(fields[4]));
                if (w.name.equals(DIRECT)) {
                    for (int j : new int[]{5, 6, 7, 11, 12, 13, 14, 15, 16}) {
                        assertEquals(0, Long.parseLong(fields[j]), "Direct updates must skip graph stages");
                    }
                    if (capture % 2 == 0) assertTrue(Long.parseLong(fields[17]) > 0);
                } else {
                    for (int j = 5; j < 8; j++) assertTrue(Long.parseLong(fields[j]) > 0);
                    assertEquals(0, Long.parseLong(fields[17]));
                    assertEquals(0, Long.parseLong(fields[18]));
                }
                for (int j = 9; j < fields.length; j++) assertTrue(Long.parseLong(fields[j]) >= 0);
                assertEquals(capture % 2 == 0 ? 1 : 0, Integer.parseInt(fields[8]));
                rows += Long.parseLong(fields[7]);
                captureBytes += Long.parseLong(fields[9]);
                workerBytes += Long.parseLong(fields[11]) + Long.parseLong(fields[13]) + Long.parseLong(fields[15]);
                w.directWriteBytes += Long.parseLong(fields[17]);
            }
            assertEquals(w.projectedRows, rows);
            assertTrue(w.serverBytes >= captureBytes && w.workerBytes >= workerBytes + w.directWriteBytes);
            w.captureStageBytes = captureBytes;
            w.workerStageBytes = workerBytes;
        }
        assertEquals(lines.size(), lineIndex, "Unexpected stage samples");
    }

    private static void readProfile(Path recording, List<WindowEvidence> windows) throws IOException {
        try (var input = new RecordingFile(recording)) {
            while (input.hasMoreEvents()) {
                var event = input.readEvent();
                String type = event.getEventType().getName();
                if (!ALLOCATION.equals(type) && !PAUSE.equals(type) && !HEAP.equals(type)) continue;
                for (var w : windows) {
                    Instant start = event.getStartTime();
                    Instant end = event.getEndTime();
                    if (!start.isBefore(w.end) || end.isBefore(w.start)) continue;
                    switch (type) {
                        case ALLOCATION -> {
                            var thread = event.getThread();
                            long id = thread == null ? -1 : thread.getJavaThreadId();
                            String lane = id == w.serverId ? "server" : id == w.workerId ? "worker" : "other";
                            String threadName = thread == null ? "" : thread.getJavaName();
                            String stack = event.getStackTrace() == null ? "" : event.getStackTrace().getFrames().stream()
                                .map(frame -> frame.getMethod().getType().getName() + "." + frame.getMethod().getName()
                                    + "@" + frame.getLineNumber())
                                .collect(Collectors.joining(" <- "));
                            var site = new Site(lane, threadName == null ? "" : threadName, event.getClass("objectClass").getName(), stack);
                            w.samples.computeIfAbsent(site, ignored -> new Weight()).add(event.getLong("weight"));
                        }
                        case PAUSE -> {
                            var overlapStart = start.isAfter(w.start) ? start : w.start;
                            var overlapEnd = end.isBefore(w.end) ? end : w.end;
                            if (overlapEnd.isAfter(overlapStart)) {
                                w.pauses++;
                                w.pauseNanos += Duration.between(overlapStart, overlapEnd).toNanos();
                            }
                        }
                        case HEAP -> {
                            if ("After GC".equals(event.getString("when")) && !start.isBefore(w.lastPostGc)) {
                                w.lastPostGc = start;
                                w.postGcHeap = event.getLong("heapUsed");
                            }
                        }
                    }
                }
            }
        }
    }

    private static void writeReports(Path directory, List<WindowEvidence> windows) throws IOException {
        var report = new StringBuilder("window,workload,warmup,startUtc,elapsedNanos,ticks,items,containers,itemTypes,luaEntries,"
            + "luaTextChars,opaqueBytes,captures,edits,projectedRows,changedRows,processBytes,processBytesPerSecond,"
            + "serverBytes,serverShare,workerBytes,captureBytesPerSnapshot,captureBytesPerItem,workerBytesPerProjection,"
            + "gcPauses,gcPauseNanos,lastPostGcHeapBytes,directReadBytesPerCycle,directWriteBytesPerCycle\n");
        var sites = new StringBuilder("window,workload,lane,allocatedClass,sampleCount,estimatedBytes,thread,stack\n");
        var classes = new StringBuilder("window,workload,lane,allocatedClass,sampleCount,estimatedBytes\n");
        var summary = new StringBuilder("workload,metric,windows,min,median,max\n");
        for (var w : windows) {
            boolean direct = w.name.equals(DIRECT);
            report.append(w.ordinal).append(',').append(w.name).append(',').append(w.warmup).append(',')
                .append(w.start).append(',').append(w.elapsed).append(',').append(w.ticks).append(',')
                .append(w.items).append(',').append(w.containers).append(',').append(w.itemTypes).append(',')
                .append(w.luaEntries).append(',').append(w.luaTextChars).append(',').append(w.opaqueBytes).append(',')
                .append(w.captures).append(',').append(w.edits).append(',').append(w.projectedRows).append(',')
                .append(w.changedRows).append(',').append(w.processBytes).append(',').append(w.rate()).append(',')
                .append(w.serverBytes).append(',').append((double) w.serverBytes / w.processBytes).append(',')
                .append(w.workerBytes).append(',').append(direct ? "" : w.perCapture(w.captureStageBytes)).append(',')
                .append(direct ? "" : w.perCapture((double) w.captureStageBytes / w.items)).append(',')
                .append(direct ? "" : w.perCapture(w.workerStageBytes)).append(',').append(w.pauses).append(',')
                .append(w.pauseNanos).append(',').append(w.postGcHeap < 0 ? "" : w.postGcHeap).append(',')
                .append(direct ? w.perCapture(w.captureStageBytes) : "").append(',')
                .append(direct ? w.perCapture(w.directWriteBytes) : "").append('\n');
            var byClass = new HashMap<Site, Weight>();
            for (var entry : ranked(w.samples)) {
                Site site = entry.getKey();
                Weight weight = entry.getValue();
                appendSite(sites, w, site, weight);
                sites.append(',').append(quote(site.thread)).append(',').append(quote(site.stack)).append('\n');
                byClass.computeIfAbsent(new Site(site.lane, "", site.type, ""), ignored -> new Weight())
                    .merge(weight);
            }
            for (var entry : ranked(byClass)) {
                appendSite(classes, w, entry.getKey(), entry.getValue());
                classes.append('\n');
            }
        }
        for (String name : List.of("idle", "apples", DIRECT, "apples-250", "nested-mixed", "lua-small", "opaque")) {
            var group = windows.stream().filter(w -> !w.warmup && w.name.equals(name)).toList();
            spread(summary, name, "processBytesPerSecond", group, WindowEvidence::rate);
            spread(summary, name, "gcPauseNanos", group, w -> w.pauseNanos);
            if (name.equals(DIRECT)) {
                spread(summary, name, "readBytesPerCycle", group, w -> (double) w.captureStageBytes / w.captures);
                spread(summary, name, "directWriteBytesPerCycle", group, w -> (double) w.directWriteBytes / w.captures);
            } else if (!name.equals("idle")) {
                spread(summary, name, "captureBytesPerSnapshot", group, w -> (double) w.captureStageBytes / w.captures);
                spread(summary, name, "workerBytesPerProjection", group, w -> (double) w.workerStageBytes / w.captures);
            }
        }
        Files.writeString(directory.resolve("player-allocation-windows.csv"), report);
        Files.writeString(directory.resolve("player-allocation-sites.csv"), sites);
        Files.writeString(directory.resolve("player-allocation-classes.csv"), classes);
        Files.writeString(directory.resolve("player-allocation-summary.csv"), summary);
    }

    private static void spread(StringBuilder report, String name, String metric, List<WindowEvidence> windows,
            java.util.function.ToDoubleFunction<WindowEvidence> measure) {
        double[] values = windows.stream().mapToDouble(measure).sorted().toArray();
        int n = values.length;
        double median = (values[(n - 1) / 2] + values[n / 2]) / 2;
        report.append(name).append(',').append(metric).append(',').append(n).append(',').append(values[0])
            .append(',').append(median).append(',').append(values[n - 1]).append('\n');
    }

    private static List<Map.Entry<Site, Weight>> ranked(Map<Site, Weight> sites) {
        return sites.entrySet().stream().sorted(
            Comparator.<Map.Entry<Site, Weight>>comparingLong(entry -> entry.getValue().bytes).reversed()
                .thenComparing(entry -> entry.getKey().lane)
                .thenComparing(entry -> entry.getKey().type)
                .thenComparing(entry -> entry.getKey().thread)
                .thenComparing(entry -> entry.getKey().stack)).toList();
    }

    private static void appendSite(StringBuilder csv, WindowEvidence window, Site site, Weight weight) {
        csv.append(window.ordinal).append(',').append(window.name).append(',').append(site.lane).append(',')
            .append(quote(site.type)).append(',').append(weight.count).append(',').append(weight.bytes);
    }

    private static String quote(String value) { return "\"" + value.replace("\"", "\"\"") + "\""; }

    private record Site(String lane, String thread, String type, String stack) { }

    private static final class Weight {
        long count, bytes;
        void add(long weight) { count++; bytes += weight; }
        void merge(Weight other) { count += other.count; bytes += other.bytes; }
    }

    private static final class WindowEvidence {
        final int ordinal, ticks, items, containers, itemTypes, luaEntries, luaTextChars, opaqueBytes, captures, edits;
        final long elapsed, projectedRows, changedRows, processBytes, serverBytes, workerBytes, serverId, workerId;
        final boolean warmup;
        final String name;
        final Instant start, end;
        final Map<Site, Weight> samples = new HashMap<>();
        long captureStageBytes, workerStageBytes, directWriteBytes, pauses, pauseNanos, postGcHeap = -1;
        Instant lastPostGc = Instant.MIN;

        WindowEvidence(RecordedEvent event) {
            ordinal = event.getInt("ordinal");
            ticks = event.getInt("ticks");
            items = event.getInt("items");
            containers = event.getInt("containers");
            itemTypes = event.getInt("itemTypes");
            luaEntries = event.getInt("luaEntries");
            luaTextChars = event.getInt("luaTextChars");
            opaqueBytes = event.getInt("opaqueBytes");
            captures = event.getInt("captures");
            edits = event.getInt("edits");
            elapsed = event.getLong("elapsedNanos");
            projectedRows = event.getLong("projectedRows");
            changedRows = event.getLong("changedRows");
            processBytes = event.getLong("processBytes");
            serverBytes = event.getLong("serverBytes");
            workerBytes = event.getLong("workerBytes");
            workerId = event.getLong("workerId");
            serverId = event.getThread().getJavaThreadId();
            warmup = event.getBoolean("warmup");
            name = event.getString("workload");
            start = event.getStartTime();
            end = event.getEndTime();
        }

        double rate() { return processBytes * 1e9 / elapsed; }

        Object perCapture(double bytes) { return captures == 0 ? "" : bytes / captures; }
    }
}
