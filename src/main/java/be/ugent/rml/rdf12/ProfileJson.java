package be.ugent.rml.rdf12;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.async.ByteArrayFeeder;
import org.apache.jena.riot.RiotException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Bound and scan one complete JSON text before interpreting any of its members. */
final class ProfileJson {
    static final int MAX_BYTES = 1_048_576;
    static final int MAX_STRING = 8_192;
    static final int MAX_EVENTS = 65_536;
    static final int MAX_ROWS = 4_096;
    static final int MAX_GRAPHS = 128;
    static final int MAX_TRIPLES = 8;

    private static final Pattern NUMBER = Pattern.compile("-?(?:0|[1-9][0-9]*+)(?:\\.[0-9]++)?(?:[eE][+-]?[0-9]++)?");
    private static final JsonFactory FACTORY = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNameLength(MAX_BYTES).maxNumberLength(MAX_BYTES).build()).build();
    private final String source;
    private int events;

    private ProfileJson(String source) {
        this.source = source;
    }

    static RiotException error(String code, String at) {
        return new RiotException("JSONLD13-V1 " + code + " " + at);
    }

    static String child(String path, String key) {
        return path + "/" + key.replace("~", "~0").replace("/", "~1");
    }

    static void limit(boolean exceeded, String at) {
        if (exceeded) throw error("LIMIT", at);
    }

    static Object read(InputStream stream) {
        byte[] bytes;
        try {
            bytes = stream.readNBytes(MAX_BYTES + 1);
        } catch (IOException | RuntimeException e) {
            throw new RiotException("JSONLD13-V1 IO doc#", e);
        }
        return parse(bytes, "doc#");
    }

    static Object parse(byte[] input, String source) {
        if (input.length >= 3 && input[0] == (byte) 0xef && input[1] == (byte) 0xbb && input[2] == (byte) 0xbf) {
            throw error("ENCODING", source);
        }
        try {
            UTF_8.newDecoder().decode(ByteBuffer.wrap(input));
        } catch (CharacterCodingException ex) {
            // A final UTF-8 scalar can straddle the document limit.
            if (input.length > MAX_BYTES) {
                var decoder = UTF_8.newDecoder();
                var status = decoder.decode(ByteBuffer.wrap(input), java.nio.CharBuffer.allocate(input.length), false);
                limit(!status.isError(), source);
            }
            throw error("ENCODING", source);
        }
        limit(input.length > MAX_BYTES, source);
        // The blocking parser reads ahead into the value before returning a field name.
        // Use token boundaries so a later syntax error cannot mask a duplicate or oversized key.
        try (JsonParser parser = FACTORY.createNonBlockingByteArrayParser()) {
            var feeder = (ByteArrayFeeder) parser.getNonBlockingInputFeeder();
            feeder.feedInput(input, 0, input.length);
            feeder.endOfInput();
            Object root = new ProfileJson(source).value(parser, next(parser), 0);
            if (next(parser) != null) throw error("JSON", source);
            return root;
        } catch (IOException ex) {
            throw error("JSON", source);
        }
    }

    private static JsonToken next(JsonParser parser) throws IOException {
        JsonToken token = parser.nextToken();
        // At the byte boundary a number or trailing whitespace may still need the EOF signal.
        if (token == JsonToken.NOT_AVAILABLE) token = parser.nextToken();
        // At EOF Jackson can otherwise return a number with an unfinished fraction or exponent.
        if (token != null && token.isNumeric() && !NUMBER.matcher(parser.getText()).matches()) {
            throw new IOException("Invalid JSON number");
        }
        return token;
    }

    record NumberToken(String text) {}

    private String string(JsonParser parser) throws IOException {
        String value = parser.getText();
        if (!NativeTerms.scalar(value)) throw error("JSON", source);
        limit(value.getBytes(UTF_8).length > MAX_STRING, source);
        return value;
    }

    private static int compareKeys(String left, String right) {
        int i = 0;
        while (i < left.length() && i < right.length()) {
            int a = left.codePointAt(i);
            int b = right.codePointAt(i);
            if (a != b) return Integer.compare(a, b);
            i += Character.charCount(a);
        }
        return Integer.compare(left.length(), right.length());
    }

    private Object value(JsonParser parser, JsonToken token, int depth) throws IOException {
        if (token == null || !token.isStructStart() && !token.isScalarValue()) throw error("JSON", source);
        limit(++events > MAX_EVENTS || token.isStructStart() && depth >= 64, source);
        return switch (token) {
            case START_OBJECT -> {
                var fields = new TreeMap<String, Object>(ProfileJson::compareKeys);
                while (next(parser) != JsonToken.END_OBJECT) {
                    if (!parser.hasToken(JsonToken.FIELD_NAME)) throw error("JSON", source);
                    limit(++events > MAX_EVENTS, source);
                    String name = string(parser);
                    if (fields.containsKey(name)) throw error("DUPLICATE", source);
                    fields.put(name, value(parser, next(parser), depth + 1));
                }
                yield fields;
            }
            case START_ARRAY -> {
                var items = new ArrayList<>();
                while (next(parser) != JsonToken.END_ARRAY) {
                    items.add(value(parser, parser.currentToken(), depth + 1));
                }
                yield items;
            }
            case VALUE_STRING -> string(parser);
            case VALUE_NUMBER_FLOAT, VALUE_NUMBER_INT -> new NumberToken(parser.getText());
            case VALUE_TRUE -> Boolean.TRUE;
            case VALUE_FALSE -> Boolean.FALSE;
            case VALUE_NULL -> null;
            default -> throw error("JSON", source);
        };
    }
}
