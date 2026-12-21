package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.Wire;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.FilterOutputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import zombie.ZomboidFileSystem;
import zombie.core.skinnedmodel.advancedanimation.AdvancedAnimator;
import zombie.network.GameServer;
import zombie.scripting.ScriptManager;

/** One immutable content generation for the lifetime of the loaded server registries. */
final class CompanionContent implements AutoCloseable {
    private record Mod(String id, Path common, Path version) { }
    private record Snapshot(Path archive, Wire.ContentOffer offer) { }
    private record Tree(Path root, Map<Path, BasicFileAttributes> attributes) { }
    private final Path archive;
    private final Wire.Checksums checksums;
    private final Thread worker;
    private volatile Snapshot snapshot;
    private volatile boolean failed;
    private volatile boolean closed;
    private long extractedBytes;
    private int entries;
    private final byte[] transferBuffer = new byte[64 * 1024];
    private final List<Tree> capturedTrees = new ArrayList<>();

    CompanionContent() throws IOException {
        // Capture the effective loaded registry and checksum values on the server owner thread.
        var fs = ZomboidFileSystem.instance;
        var mods = new ArrayList<Mod>();
        for (String id : List.copyOf(fs.getModIDs())) {
            String directory = fs.getModDir(id);
            if (directory == null) throw new IOException("Missing loaded mod directory: " + id);
            var metadata = fs.getModInfoForDir(directory);
            mods.add(new Mod(id, Path.of(metadata.getCommonDir()), Path.of(metadata.getVersionDir())));
        }
        checksums = new Wire.Checksums(GameServer.checksum, ScriptManager.instance.getChecksum(), AdvancedAnimator.getChecksum());
        archive = Files.createTempFile("npc-companion-content-", ".zip");
        worker = Thread.ofPlatform().daemon().name("npc-companion-content").unstarted(() -> build(List.copyOf(mods)));
        worker.start();
    }

    private void build(List<Mod> mods) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var zip = new ZipOutputStream(new DigestOutputStream(new BufferedOutputStream(new BoundedArchiveStream(Files.newOutputStream(archive))), digest))) {
                zip.setLevel(Deflater.BEST_SPEED);
                entry(zip, "order.bin");
                var order = new DataOutputStream(zip);
                order.writeInt(mods.size());
                for (Mod mod : mods) {
                    order.writeUTF(mod.id());
                    order.writeUTF(mod.version().getFileName().toString());
                }
                extractedBytes = order.size();
                zip.closeEntry();
                entry(zip, "mods/");
                zip.closeEntry();
                for (int i = 0; i < mods.size(); i++) {
                    Mod mod = mods.get(i);
                    String root = "mods/" + i + "/";
                    entry(zip, root);
                    zip.closeEntry();
                    addTree(zip, mod.common(), root + "common/");
                    addTree(zip, mod.version(), root + mod.version().getFileName() + "/");
                }
            }
            verifyTrees();
            var offer = new Wire.ContentOffer(HexFormat.of().formatHex(digest.digest()), Files.size(archive));
            if (!closed) {
                snapshot = new Snapshot(archive, offer);
                System.out.printf("NPC_COMPANION_CONTENT_READY mods=%d bytes=%d digest=%s%n", mods.size(), offer.size(), offer.digest());
            }
        } catch (Exception error) {
            failed = true;
            System.err.println("NPC_COMPANION_CONTENT_FAILED " + error.getMessage());
        } finally {
            capturedTrees.clear();
            if (failed || closed) deleteArchive();
        }
    }

    private void addTree(ZipOutputStream zip, Path root, String prefix) throws IOException {
        var attributes = new LinkedHashMap<Path, BasicFileAttributes>();
        capturedTrees.add(new Tree(root, attributes));
        for (Path path : listTree(root)) {
            checkOpen();
            var before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            attributes.put(path, before);
            String name = prefix + root.relativize(path).toString().replace('\\', '/');
            if (before.isDirectory()) {
                entry(zip, name.endsWith("/") ? name : name + "/");
            } else if (before.isRegularFile()) {
                extractedBytes = Math.addExact(extractedBytes, before.size());
                if (extractedBytes > Wire.MAX_EXTRACTED_BYTES) throw new IOException("Mod content exceeds snapshot limit");
                entry(zip, name);
                long copied = copyFile(path, zip, before.size());
                var after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (copied != before.size() || !sameFile(before, after)) {
                    throw new IOException("Mod changed during snapshot: " + path);
                }
            } else {
                throw new IOException("Unsupported mod file: " + path);
            }
            zip.closeEntry();
        }
    }

    private List<Path> listTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (var walk = Files.walk(root)) {
            var paths = walk.limit(Wire.MAX_ARCHIVE_ENTRIES + 1L).sorted().toList();
            if (paths.size() > Wire.MAX_ARCHIVE_ENTRIES) throw new IOException("Too many mod files");
            return paths;
        }
    }

    private long copyFile(Path path, ZipOutputStream zip, long expected) throws IOException {
        long copied = 0;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            for (int size; (size = input.read(transferBuffer)) != -1;) {
                checkOpen();
                copied += size;
                if (copied > expected) throw new IOException("Mod grew during snapshot: " + path);
                zip.write(transferBuffer, 0, size);
            }
        }
        return copied;
    }

    private void verifyTrees() throws IOException {
        // Check earlier trees again after the entire snapshot has been written.
        for (Tree tree : capturedTrees) {
            checkOpen();
            if (!listTree(tree.root()).equals(List.copyOf(tree.attributes().keySet()))) {
                throw new IOException("Mod tree changed during snapshot: " + tree.root());
            }
            for (var entry : tree.attributes().entrySet()) {
                checkOpen();
                var current = Files.readAttributes(entry.getKey(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!sameFile(entry.getValue(), current)) throw new IOException("Mod changed during snapshot: " + entry.getKey());
            }
        }
    }

    private static boolean sameFile(BasicFileAttributes before, BasicFileAttributes after) {
        return before.isDirectory() == after.isDirectory() && before.isRegularFile() == after.isRegularFile()
                && before.size() == after.size() && before.lastModifiedTime().equals(after.lastModifiedTime())
                && Objects.equals(before.fileKey(), after.fileKey());
    }

    private void checkOpen() throws IOException {
        if (closed || Thread.currentThread().isInterrupted()) throw new IOException("Content snapshot cancelled");
    }

    private static final class BoundedArchiveStream extends FilterOutputStream {
        private long written;
        BoundedArchiveStream(OutputStream output) { super(output); }

        @Override public void write(int value) throws IOException {
            reserve(1);
            out.write(value);
        }

        @Override public void write(byte[] data, int offset, int length) throws IOException {
            reserve(length);
            out.write(data, offset, length);
        }

        private void reserve(int length) throws IOException {
            written += length;
            if (written > Wire.MAX_ARCHIVE_BYTES) throw new IOException("Content archive exceeds limit");
        }
    }

    private void entry(ZipOutputStream zip, String name) throws IOException {
        if (++entries > Wire.MAX_ARCHIVE_ENTRIES) throw new IOException("Too many mod files");
        var entry = new ZipEntry(name);
        entry.setTime(0);
        zip.putNextEntry(entry);
    }

    Wire.ContentOffer offer() { return snapshot == null ? null : snapshot.offer(); }
    boolean failed() { return failed; }

    byte[] read(String digest, long offset) throws IOException {
        var current = snapshot;
        if (current == null || !current.offer().digest().equals(digest) || offset < 0 || offset >= current.offer().size()) {
            throw new IOException("Invalid content fetch");
        }
        int count = (int) Math.min(Wire.CONTENT_BLOCK_SIZE, current.offer().size() - offset);
        byte[] data = new byte[count];
        try (var input = new RandomAccessFile(current.archive().toFile(), "r")) {
            input.seek(offset);
            input.readFully(data);
        }
        return data;
    }

    boolean accepts(String digest, Wire.Checksums proof) {
        var current = snapshot;
        if (current == null || !current.offer().digest().equals(digest)) return false;
        boolean lua = checksums.lua().equals(proof.lua());
        boolean scripts = checksums.scripts().equals(proof.scripts());
        boolean animations = checksums.animations().equals(proof.animations());
        if (!lua || !scripts || !animations) {
            System.out.printf("NPC_COMPANION_CHECKSUM_MISMATCH lua=%s scripts=%s animations=%s%n", lua, scripts, animations);
        }
        return lua && scripts && animations;
    }

    @Override public void close() {
        closed = true;
        worker.interrupt();
        try {
            worker.join(1_000);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        if (!worker.isAlive()) deleteArchive();
    }

    private void deleteArchive() {
        try {
            Files.deleteIfExists(archive);
        } catch (IOException error) {
            System.err.println("NPC_COMPANION_CONTENT_CLEANUP_FAILED " + error.getMessage());
        }
    }
}
