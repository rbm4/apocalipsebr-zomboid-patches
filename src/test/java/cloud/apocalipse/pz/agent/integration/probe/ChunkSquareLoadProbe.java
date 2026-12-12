package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.experimental.chunks.PostgresChunks;
import cloud.apocalipse.pz.agent.experimental.chunks.PostgresChunkSquares;
import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import com.sun.management.ThreadMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.LongAdder;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import zombie.iso.IsoChunk;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Measures the production database lookup and native decode on the loader thread. */
public final class ChunkSquareLoadProbe {
    private static final String LOADER = "zombie.network.ServerChunkLoader$LoaderThread";
    private static final String DESCRIPTOR = "(Lzombie/iso/IsoChunk;IILjava/nio/ByteBuffer;)Z";
    private static final ThreadMXBean ALLOCATIONS = ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean
        && bean.isThreadAllocatedMemoryEnabled() ? bean : null;
    private static final Totals SQUARES = new Totals();
    private static final Totals FALLBACK = new Totals();

    private ChunkSquareLoadProbe() { }

    static AgentBuilder configure(AgentBuilder builder) {
        return builder.type(named(LOADER)).transform((dynamic, type, loader, module, domain) -> dynamic
            .visit(OptimizationVisitor.method("run", "()V", downstream -> new MethodVisitor(Opcodes.ASM9, downstream) {
                private int sites;

                @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
                    if (opcode == Opcodes.INVOKESTATIC && owner.equals(PostgresChunks.class.getName().replace('.', '/'))
                            && name.equals("loadChunk") && descriptor.equals(DESCRIPTOR)) {
                        sites++;
                        OptimizationVisitor.callStatic(mv, ChunkSquareLoadProbe.class, "load", DESCRIPTOR);
                    } else {
                        super.visitMethodInsn(opcode, owner, name, descriptor, itf);
                    }
                }

                @Override public void visitEnd() {
                    OptimizationVisitor.requireMatches("PostgreSQL chunk load sample", sites, 1);
                    super.visitEnd();
                }
            })));
    }

    public static boolean load(IsoChunk chunk, int wx, int wy, ByteBuffer pending) throws IOException {
        if (pending != null) return PostgresChunks.loadChunk(chunk, wx, wy, pending);
        long squareLoads = PostgresChunkSquares.stats().squareLoads();
        long start = System.nanoTime();
        long before = ALLOCATIONS == null ? 0 : ALLOCATIONS.getCurrentThreadAllocatedBytes();
        try {
            return PostgresChunks.loadChunk(chunk, wx, wy, null);
        } finally {
            long allocated = ALLOCATIONS == null ? 0 : ALLOCATIONS.getCurrentThreadAllocatedBytes() - before;
            long elapsed = System.nanoTime() - start;
            Totals totals = PostgresChunkSquares.stats().squareLoads() == squareLoads ? FALLBACK : SQUARES;
            totals.bytes.add(allocated);
            totals.nanos.add(elapsed);
            totals.calls.increment();
        }
    }

    static void write(Path directory) throws IOException {
        Files.writeString(directory.resolve("chunk-square-load-cost.csv"),
            "source,loader_calls,wall_nanos,allocated_bytes\n" + SQUARES.row("squares") + FALLBACK.row("fallback"));
    }

    private static final class Totals {
        final LongAdder calls = new LongAdder();
        final LongAdder nanos = new LongAdder();
        final LongAdder bytes = new LongAdder();

        String row(String source) {
            return source + "," + calls.sum() + "," + nanos.sum() + "," + (ALLOCATIONS == null ? -1 : bytes.sum()) + "\n";
        }
    }
}
