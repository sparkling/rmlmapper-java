package be.ugent.rml.rdf12;

import be.ugent.idlab.knows.dataio.access.LocalFileAccess;
import be.ugent.idlab.knows.dataio.record.Record;
import be.ugent.idlab.knows.dataio.record.RecordValue;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;

import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static be.ugent.rml.rdf12.NativeMapping.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Select rows from one validated JSON document. Preserve number spellings until term rendering. */
final class StrictJsonPath extends Record {
    private static final JsonFactory JSON = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private final Map<String, RecordValue> fields = new LinkedHashMap<>();

    private StrictJsonPath(Object item, Map<String, StructuralPath> selectors) {
        // Validate each selected row once. An unmatched join must not mask an invalid field.
        selectors.forEach((name, path) -> {
            if (path == null) {
                require(item instanceof Map<?, ?> map && map.containsKey(name), "Missing JSON member: " + name);
                Object value = ((Map<?, ?>) item).get(name);
                fields.put(name, value == null ? RecordValue.empty() : RecordValue.ok(scalar(value)));
            } else {
                List<Object> values = path.read(item);
                for (Object value : values) scalar(value);
                fields.put(name, RecordValue.ok(values));
            }
        });
    }

    // Do not turn a JSON number into a double, even as an intermediate representation.
    record Numeric(String lexical) {
        BigDecimal joinKey() { return new BigDecimal(lexical).stripTrailingZeros(); }
        @Override public String toString() { return lexical; }
    }

    static List<Record> read(LocalFileAccess file, String expression, Set<String> references) throws IOException {
        // Compile every reference, including templates and both join sides, before selecting any rows.
        StructuralPath path = new StructuralPath(expression);
        Map<String, StructuralPath> selectors = new LinkedHashMap<>();
        for (String reference : references) {
            selectors.put(reference, bare(reference) ? null : new StructuralPath(relative(reference)));
        }
        Object root;
        try (var input = new InputStreamReader(file.getInputStream(), UTF_8.newDecoder());
             var parser = JSON.createParser(input)) {
            if (parser.nextToken() == null) throw new IOException("Empty JSONPath source");
            root = value(parser);
            if (parser.nextToken() != null) throw new IOException("Expected a single JSON document");
        }
        List<Record> rows = new ArrayList<>();
        for (Object item : path.read(root)) rows.add(new StrictJsonPath(item, selectors));
        return rows;
    }

    private static String text(JsonParser parser) throws IOException {
        String text = parser.getText();
        if (!NativeTerms.scalar(text)) throw new IOException("Malformed Unicode in JSONPath source");
        return text;
    }

    private static Object value(JsonParser parser) throws IOException {
        return switch (parser.currentToken()) {
            case START_OBJECT -> {
                Map<String, Object> fields = new LinkedHashMap<>();
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    String name = text(parser);
                    parser.nextToken();
                    fields.put(name, value(parser));
                }
                yield fields;
            }
            case START_ARRAY -> {
                List<Object> values = new ArrayList<>();
                while (parser.nextToken() != JsonToken.END_ARRAY) values.add(value(parser));
                yield values;
            }
            case VALUE_STRING -> text(parser);
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> new Numeric(parser.getText());
            case VALUE_TRUE -> Boolean.TRUE;
            case VALUE_FALSE -> Boolean.FALSE;
            case VALUE_NULL -> null;
            default -> throw new IOException("Invalid JSON value");
        };
    }

    private static Object scalar(Object value) {
        require(value instanceof String || value instanceof Numeric || value instanceof Boolean,
                "JSONPath reference must select scalar values");
        return value;
    }

    private static boolean bare(String reference) {
        return !reference.startsWith("$") && !reference.startsWith("@")
                && !reference.contains("[") && !reference.contains(".") && !reference.contains("(")
                && !reference.contains("?") && !reference.contains("]") && !reference.contains(")")
                && !reference.contains("*");
    }

    private static String relative(String reference) {
        return reference.startsWith("@") ? "$" + reference.substring(1)
                : reference.startsWith("$") ? reference
                : reference.startsWith("[") || reference.startsWith(".") ? "$" + reference : "$." + reference;
    }

    @Override public RecordValue get(String reference) {
        RecordValue value = fields.get(reference);
        return value == null ? RecordValue.notFound(reference) : value;
    }
}
