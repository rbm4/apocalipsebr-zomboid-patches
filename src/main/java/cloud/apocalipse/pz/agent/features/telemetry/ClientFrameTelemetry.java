package cloud.apocalipse.pz.agent.features.telemetry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Fixed-size local frame history. File operations run exclusively on the writer. */
final class ClientFrameTelemetry {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final long SLOW_FRAME = TimeUnit.MILLISECONDS.toNanos(50);
    private static final int WINDOW_SECONDS = 300;

    private final long origin;
    private final Bucket[] buckets = new Bucket[WINDOW_SECONDS];
    private long previousStart;
    private boolean hasPrevious;

    ClientFrameTelemetry(long origin) {
        this.origin = origin;
        Arrays.setAll(buckets, ignored -> new Bucket());
    }

    static ClientFrameTelemetry start(Path output) {
        var telemetry = new ClientFrameTelemetry(System.nanoTime());
        var writer = Executors.newSingleThreadScheduledExecutor(task ->
            Thread.ofPlatform().name("apocbr-client-frame-telemetry").daemon().unstarted(task));
        Runnable publish = new Publisher(telemetry, output);
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("apocbr-client-telemetry-shutdown")
            .unstarted(() -> {
                try {
                    writer.submit(publish).get(1, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException | TimeoutException failure) {
                    System.err.println("[ApocBR-Agent] Final client frame telemetry write did not complete.");
                } finally {
                    writer.shutdownNow();
                }
            }));
        writer.scheduleWithFixedDelay(publish, 0, 1, TimeUnit.SECONDS);
        return telemetry;
    }

    synchronized void record(long start, long end) {
        long second = secondAt(end);
        Bucket bucket = buckets[(int) (second % WINDOW_SECONDS)];
        if (bucket.second != second) bucket.reset(second);
        long elapsed = end - start;
        bucket.frames++;
        bucket.totalNanos += elapsed;
        bucket.maxNanos = Math.max(bucket.maxNanos, elapsed);
        if (elapsed >= SLOW_FRAME) bucket.slowFrames++;
        if (hasPrevious && start - previousStart > 0 && start - previousStart <= WINDOW_SECONDS * SECOND) {
            bucket.cadenceNanos += start - previousStart;
            bucket.cadenceSamples++;
        }
        previousStart = start;
        hasPrevious = true;
    }

    synchronized Summary summarize(long now) {
        long newest = secondAt(now);
        long frames = 0, totalNanos = 0, maxNanos = 0, slowFrames = 0, cadenceNanos = 0, cadenceSamples = 0;
        for (Bucket bucket : buckets) {
            if (bucket.second < 0 || bucket.second > newest || newest - bucket.second >= WINDOW_SECONDS) continue;
            frames += bucket.frames;
            totalNanos += bucket.totalNanos;
            maxNanos = Math.max(maxNanos, bucket.maxNanos);
            slowFrames += bucket.slowFrames;
            cadenceNanos += bucket.cadenceNanos;
            cadenceSamples += bucket.cadenceSamples;
        }
        return new Summary(frames, totalNanos, maxNanos, slowFrames, cadenceNanos, cadenceSamples);
    }

    private long secondAt(long now) { return Math.max(0, now - origin) / SECOND; }

    record Summary(long frames, long totalNanos, long maxNanos, long slowFrames,
                   long cadenceNanos, long cadenceSamples) {
        String json() {
            return String.format(Locale.ROOT,
                "{\"schemaVersion\":1,\"frames\":%d,\"totalNanos\":%d,\"maxNanos\":%d,"
                    + "\"slowFrames\":%d,\"cadenceNanos\":%d,\"cadenceSamples\":%d}\n",
                frames, totalNanos, maxNanos, slowFrames, cadenceNanos, cadenceSamples);
        }
    }

    private static final class Bucket {
        private long second = -1;
        private long frames, totalNanos, maxNanos, slowFrames, cadenceNanos, cadenceSamples;

        void reset(long currentSecond) {
            second = currentSecond;
            frames = totalNanos = maxNanos = slowFrames = cadenceNanos = cadenceSamples = 0;
        }
    }

    private static final class Publisher implements Runnable {
        private final ClientFrameTelemetry telemetry;
        private final Path output;
        private boolean failed;

        Publisher(ClientFrameTelemetry telemetry, Path output) {
            this.telemetry = telemetry;
            this.output = output;
        }

        @Override public void run() {
            try {
                Summary summary = telemetry.summarize(System.nanoTime());
                Path temporary = Files.createTempFile(output.getParent(), "client-frames-", ".tmp");
                try {
                    Files.writeString(temporary, summary.json());
                    Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(temporary);
                }
                failed = false;
            } catch (IOException failure) {
                if (!failed) System.err.println("[ApocBR-Agent] Could not write local client frame telemetry: " + failure);
                failed = true;
            }
        }
    }
}
