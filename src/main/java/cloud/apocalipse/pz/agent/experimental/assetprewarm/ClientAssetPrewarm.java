package cloud.apocalipse.pz.agent.experimental.assetprewarm;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;
import zombie.ZomboidFileSystem;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.scripting.ScriptBucket;
import zombie.scripting.ScriptParser;
import zombie.util.PZXmlUtil;

/** Reuses detached parser results while vanilla owns resolution and object initialization. */
public final class ClientAssetPrewarm {
    private static final long MIB = 1024 * 1024;
    private static final int MAX_XML_BYTES = 1024 * 1024;
    private static final int MAX_SCRIPT_CHARS = 2 * 1024 * 1024;
    private static final int MAX_WARM_XML_FILES = 16_384;
    private static final ParseCache<XmlInput, Element> XML = new ParseCache<>(64 * MIB, MAX_WARM_XML_FILES);
    private static final ParseCache<String, String> COMMENTS = new ParseCache<>(16 * MIB, 8192);
    private static final ParseCache<String, List<String>> TOKENS = new ParseCache<>(32 * MIB, 32768);
    private static final ParseCache<ScriptInput, ScriptParser.Block> BLOCKS = new ParseCache<>(64 * MIB, 65536);

    private ClientAssetPrewarm() { }

    public record XmlInput(Path path, String digest, int bytes) { }
    private record XmlFile(XmlInput input, byte[] contents) { }
    public record ScriptInput(String source, String scriptObject) { }
    public record Reload(long started, ParseCache.Stats xml, ParseCache.Stats comments,
                         ParseCache.Stats tokens, ParseCache.Stats blocks) { }

    public static XmlInput xmlInput(String filename) {
        if (GameServer.server || filename == null) return null;
        try {
            Path path = Path.of(filename).toAbsolutePath().normalize();
            String name = path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
            if (!name.endsWith(".xml") || !(name.contains("/media/animsets/") || name.contains("/media/actiongroups/"))) return null;
            return fingerprint(path);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static XmlInput fingerprint(Path path) {
        XmlFile file = readXmlFile(path);
        return file == null ? null : file.input();
    }

    private static XmlFile readXmlFile(Path path) {
        try (var stream = Files.newInputStream(path)) {
            byte[] bytes = stream.readNBytes(MAX_XML_BYTES + 1);
            if (bytes.length > MAX_XML_BYTES) return null;
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            return new XmlFile(new XmlInput(path, digest, bytes.length), bytes);
        } catch (IOException | NoSuchAlgorithmException | SecurityException ignored) {
            return null;
        }
    }

    /** Prepare the effective animation paths while the startup mod mapping still exists. */
    public static void prepareAnimationXml() {
        if (GameServer.server || GameClient.client) return;
        long started = System.nanoTime();
        int considered = 0;
        int prepared = 0;
        try {
            var builder = PZXmlUtil.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler() {
                @Override public void error(SAXParseException error) throws SAXException { throw error; }
                @Override public void fatalError(SAXParseException error) throws SAXException { throw error; }
            });
            ZomboidFileSystem files = ZomboidFileSystem.instance;
            for (String directory : List.of("media/animsets/", "media/actiongroups/")) {
                Object[] paths = files.getAllPathsContaining(directory, ".xml");
                Arrays.sort(paths);
                for (Object mappedPath : paths) {
                    if (considered >= MAX_WARM_XML_FILES) break;
                    if (!(mappedPath instanceof String filename) || !filename.toLowerCase(Locale.ROOT).endsWith(".xml")) continue;
                    considered++;
                    try {
                        files.validatePrefix(filename);
                        XmlFile file = readXmlFile(Path.of(filename).toAbsolutePath().normalize());
                        if (file == null || file.contents().length == 0 || XML.get(file.input()) != null) continue;
                        long weight = xmlWeight(file.input());
                        if (!XML.hasSpace(weight)) continue;
                        Element element = builder.parse(new ByteArrayInputStream(file.contents())).getDocumentElement();
                        element.normalize();
                        XML.put(file.input(), element, weight);
                        prepared++;
                    } catch (IOException | SAXException | RuntimeException ignored) {
                        // Malformed or concurrently unavailable input is left to normal loading.
                    }
                }
                if (considered >= MAX_WARM_XML_FILES) break;
            }
        } catch (Exception | LinkageError failure) {
            System.out.println("[ApocBR-Agent] Client animation XML prewarm incomplete: " + failure.getClass().getSimpleName());
        }
        System.out.printf("[ApocBR-Agent] Client animation XML prewarm: prepared %d of %d paths in %d ms%n",
            prepared, considered, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    public static Element findXml(XmlInput input) {
        if (input == null) return null;
        Element cached = XML.get(input);
        return cached == null ? null : copyXml(cached);
    }

    public static void rememberXml(XmlInput input, Element root) {
        if (GameClient.client || input == null || root == null || !input.equals(fingerprint(input.path()))) return;
        XML.put(input, copyXml(root), xmlWeight(input));
    }

    private static long xmlWeight(XmlInput input) { return 512 + 16L * input.bytes(); }

    private static Element copyXml(Element element) {
        synchronized (element) {
            return ((Document) element.getOwnerDocument().cloneNode(true)).getDocumentElement();
        }
    }

    private static boolean cacheable(String source) {
        return !GameServer.server && source != null && source.length() <= MAX_SCRIPT_CHARS;
    }

    public static String findComments(String source) {
        return cacheable(source) ? COMMENTS.get(source) : null;
    }

    public static void rememberComments(String source, String result) {
        if (!GameClient.client && cacheable(source) && result != null) {
            COMMENTS.put(source, result, 128 + 2L * (source.length() + result.length()));
        }
    }

    public static ArrayList<String> findTokens(String source) {
        if (!cacheable(source)) return null;
        List<String> tokens = TOKENS.get(source);
        return tokens == null ? null : new ArrayList<>(tokens);
    }

    public static void rememberTokens(String source, ArrayList<String> tokens) {
        if (GameClient.client || !cacheable(source) || tokens == null) return;
        long weight = 128 + 2L * source.length();
        for (String token : tokens) weight += 48 + 2L * token.length();
        TOKENS.put(source, List.copyOf(tokens), weight);
    }

    public static ScriptInput scriptInput(String source) {
        return cacheable(source) ? new ScriptInput(source, ScriptBucket.getCurrentScriptObject()) : null;
    }

    public static ScriptParser.Block findBlock(ScriptInput input) {
        if (input == null) return null;
        ScriptParser.Block cached = BLOCKS.get(input);
        return cached == null ? null : copyBlock(cached);
    }

    public static void rememberBlock(ScriptInput input, ScriptParser.Block block) {
        if (GameClient.client || input == null || block == null) return;
        if (!java.util.Objects.equals(input.scriptObject(), ScriptBucket.getCurrentScriptObject())) return;
        long weight = 128 + 2L * input.source().length() + blockWeight(block);
        if (weight <= 64 * MIB) BLOCKS.put(input, copyBlock(block), weight);
    }

    private static long blockWeight(ScriptParser.Block block) {
        long weight = 256 + textWeight(block.type) + textWeight(block.id)
            + textWeight(block.comment) + textWeight(block.getUid());
        for (ScriptParser.BlockElement element : block.elements) {
            if (element instanceof ScriptParser.Block child) weight += blockWeight(child);
            else if (element instanceof ScriptParser.Value value) weight += 64 + textWeight(value.string);
        }
        return weight;
    }

    private static long textWeight(String text) { return text == null ? 0 : 32 + 2L * text.length(); }

    /** Vanilla embeds the current script-object ID in its private UID field. */
    private static final class BlockUid {
        static final Field FIELD = resolve();

        private static Field resolve() {
            try {
                Field field = ScriptParser.Block.class.getDeclaredField("uid");
                return field.trySetAccessible() ? field : null;
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                return null;
            }
        }
    }

    private static ScriptParser.Block copyBlock(ScriptParser.Block original) {
        ScriptParser.Block block = new ScriptParser.Block();
        block.type = original.type;
        block.id = original.id;
        block.comment = original.comment;
        if (original.getUid() != null) {
            if (BlockUid.FIELD == null) throw new IllegalStateException("Script block UID unavailable");
            try {
                BlockUid.FIELD.set(block, original.getUid());
            } catch (IllegalAccessException failure) {
                throw new IllegalStateException(failure);
            }
        }
        for (ScriptParser.BlockElement element : original.elements) {
            if (element instanceof ScriptParser.Block child) {
                ScriptParser.Block copy = copyBlock(child);
                block.children.add(copy);
                block.elements.add(copy);
            } else if (element instanceof ScriptParser.Value value) {
                ScriptParser.Value copy = new ScriptParser.Value();
                copy.string = value.string;
                block.values.add(copy);
                block.elements.add(copy);
            } else throw new IllegalStateException("Unknown script block element");
        }
        return block;
    }

    public static Reload beginReload(String reason) {
        if (GameServer.server || !"ConnectedToServer".equals(reason)) return null;
        return new Reload(System.nanoTime(), XML.stats(), COMMENTS.stats(), TOKENS.stats(), BLOCKS.stats());
    }

    public static void endReload(Reload reload) {
        if (reload == null) return;
        System.out.printf("[ApocBR-Agent] Client asset prewarm reload %d ms: XML %s, comments %s, tokens %s, blocks %s%n",
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reload.started()),
            delta(reload.xml(), XML.stats()), delta(reload.comments(), COMMENTS.stats()),
            delta(reload.tokens(), TOKENS.stats()), delta(reload.blocks(), BLOCKS.stats()));
    }

    private static String delta(ParseCache.Stats before, ParseCache.Stats after) {
        return "%d hits/%d misses (%d existing entries)".formatted(after.hits() - before.hits(),
            after.misses() - before.misses(), before.entries());
    }
}
