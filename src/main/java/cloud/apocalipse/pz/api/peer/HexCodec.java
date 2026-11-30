package cloud.apocalipse.pz.api.peer;

import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** ASCII hex for serialized bytes and fixed-width integer schemas shared with the BPLib Lua codec. */
public final class HexCodec {
    private static final HexFormat HEX = HexFormat.of().withUpperCase();

    private final CompiledField[] fields;
    private final int size;

    private HexCodec(CompiledField[] fields, int size) {
        this.fields = fields;
        this.size = size;
    }

    /** Encodes serialized bytes as uppercase ASCII hex, two digits per byte. */
    public static String packBytes(byte[] bytes) {
        return HEX.formatHex(bytes);
    }

    /** Decodes an even number of uppercase or lowercase ASCII hex digits. */
    public static byte[] unpackBytes(String payload) {
        return HEX.parseHex(payload);
    }

    /** The width is the number of hex digits on the wire. Signed fields use two's complement. */
    public record Field(String name, int width, boolean signed) {
        public Field(String name, int width) {
            this(name, width, false);
        }

        public Field {
            if (name == null || name.isEmpty() || width < 1 || width > 6) {
                throw new IllegalArgumentException("Expected a field name and a width of 1 to 6 hex digits");
            }
        }
    }

    /** Compiles fields in wire order. Field names must be unique within the schema. */
    public static HexCodec compile(Field... schema) {
        Objects.requireNonNull(schema, "schema");
        if (schema.length == 0) throw new IllegalArgumentException("Hex schema must have at least one field");
        var names = new HashSet<String>();
        var fields = new CompiledField[schema.length];
        int offset = 0;
        for (int index = 0; index < schema.length; index++) {
            Field field = Objects.requireNonNull(schema[index], "field");
            if (!names.add(field.name())) throw new IllegalArgumentException("Duplicate hex field: " + field.name());
            int modulus = 1 << (4 * field.width());
            int minimum = field.signed() ? -modulus / 2 : 0;
            fields[index] = new CompiledField(field.name(), offset, field.width(), modulus, minimum);
            offset = Math.addExact(offset, field.width());
        }
        return new HexCodec(fields, offset);
    }

    /** The encoded size in ASCII bytes. */
    public int size() {
        return size;
    }

    /** Encodes the named integers as uppercase hex, rejecting missing or out-of-range values. */
    public String pack(Map<String, Integer> values) {
        Objects.requireNonNull(values, "values");
        var payload = new StringBuilder(size);
        for (var field : fields) {
            Integer value = values.get(field.name());
            if (value == null || value < field.minimum() || value > field.maximum()) {
                throw new IllegalArgumentException("Missing or out-of-range hex field: " + field.name());
            }
            int bits = value < 0 ? value + field.modulus() : value;
            payload.append(HEX.toHexDigits(bits, field.width()));
        }
        return payload.toString();
    }

    /** Decodes an exact-length payload using uppercase or lowercase ASCII hex digits. */
    public Map<String, Integer> unpack(String payload) {
        Objects.requireNonNull(payload, "payload");
        if (payload.length() != size) throw new IllegalArgumentException("Expected " + size + " ASCII hex digits");
        var values = new LinkedHashMap<String, Integer>();
        for (var field : fields) {
            int bits = HexFormat.fromHexDigits(payload, field.offset(), field.offset() + field.width());
            values.put(field.name(), bits > field.maximum() ? bits - field.modulus() : bits);
        }
        return values;
    }

    private record CompiledField(String name, int offset, int width, int modulus, int minimum) {
        int maximum() {
            return modulus + minimum - 1;
        }
    }
}
