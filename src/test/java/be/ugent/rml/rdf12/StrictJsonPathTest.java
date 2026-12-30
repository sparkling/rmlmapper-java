package be.ugent.rml.rdf12;

import be.ugent.rml.cli.Main;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.sparql.core.Quad;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class StrictJsonPathTest {
    @TempDir Path dir;
    private static final String NS = "https://example.org/";
    private static final String MAPPING = """
            @prefix m: <http://w3id.org/rml/> .
            @prefix ex: <https://example.org/> .
            ex:reading a m:NonAssertedTriplesMap;
                m:logicalSource [m:source "data.json"; m:referenceFormulation m:JSONPath; m:iterator "$.items[*]"];
                m:subject ex:sensor;
                m:predicateObjectMap [m:predicate ex:reading; m:objectMap [m:reference "result"]].
            ex:report m:logicalSource [m:source "ids.json"; m:referenceFormulation m:JSONPath; m:iterator "$[*]"];
                m:subjectMap [m:starMap [m:quotedTriplesMap ex:reading;
                    m:joinCondition [m:parent "key"; m:child "id"]; m:reifierMap [m:constant ex:report]]].
            """;

    private Set<Quad> execute(String key, String rows) throws Exception {
        return execute(MAPPING, "[{\"id\":" + key + "}]", rows);
    }

    private Set<Quad> execute(String mapping, String ids, String rows) throws Exception {
        Files.writeString(dir.resolve("map.ttl"), mapping);
        Files.writeString(dir.resolve("data.json"), "{\"items\":[" + rows + "]}");
        Files.writeString(dir.resolve("ids.json"), ids);
        Main.run(new String[]{"--rdf12", "-m", "map.ttl", "-s", "jsonld13", "-o", "out.json"}, dir.toString());
        try (var input = Files.newInputStream(dir.resolve("out.json"))) {
            return Set.copyOf(JsonLd13.read(input));
        }
    }

    private static Quad observation(String value) {
        var triple = NodeFactory.createTripleTerm(NodeFactory.createURI(NS + "sensor"),
                NodeFactory.createURI(NS + "reading"), NodeFactory.createLiteralString(value));
        return new Quad(Quad.defaultGraphNodeGenerated, NodeFactory.createURI(NS + "report"),
                NodeFactory.createURI("http://www.w3.org/1999/02/22-rdf-syntax-ns#reifies"), triple);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2.000000000000000001,2.000000000000000002", "10000000000000000.0,10000000000000001.0",
            "1e450,1e460", "3e-420,4e-420", "12.50,\"12.50\"", "true,\"true\""})
    void separateJoinKeys(String pair) throws Exception {
        String[] keys = pair.split(",");
        String rows = """
                {"key":%s,"result":7.4000},{"key":%s,"result":12}
                """.formatted(keys[0], keys[1]);
        assertEquals(Set.of(observation("7.4000")), execute(keys[0], rows));
    }

    @Test
    void numericJoinPreservesTheResultSpelling() throws Exception {
        assertEquals(Set.of(observation("1.002e+03")), execute("15.0", """
                {"key":15,"result":1.002e+03}
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"region\":\"north\"}", "[1]", "[]"})
    void containerIsNotAJoinKey(String key) throws Exception {
        var output = Files.writeString(dir.resolve("out.json"), "previous");
        assertThrows(IllegalArgumentException.class, () -> execute(key, "{\"key\":" + key + ",\"result\":1}"));
        assertEquals("previous", Files.readString(output));
    }

    @Test
    void objectIsNotALiteral() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> execute("5", """
                {"key":5,"result":{"nested":1}}
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "[null]", "[null,null]"})
    void nullSelectionsNeverJoin(String missing) throws Exception {
        String path = missing.equals("null") ? "" : "[*]";
        String valid = path.isEmpty() ? "12" : "[null,12]";
        String mapping = MAPPING.replace("\"key\"", "\"key" + path + "\"").replace("\"id\"", "\"id" + path + "\"");
        assertEquals(Set.of(observation("matched")), execute(mapping, """
                [{"id":%s},{"id":%s}]
                """.formatted(missing, valid), """
                {"key":%s,"result":"absent"},{"key":%s,"result":"matched"}
                """.formatted(missing, valid)));
    }

    @Test
    void containersCannotSupplyTemplateValues() throws Exception {
        String mapping = MAPPING.replace("m:reference \"result\"", "m:template \"https://example.org/value/{result}\"");
        var output = Files.writeString(dir.resolve("out.json"), "previous");
        assertThrows(IllegalArgumentException.class, () -> execute(mapping, "[{\"id\":3}]", """
                {"key":3,"result":{"from":"a","to":"b"}}
                """));
        assertEquals("previous", Files.readString(output));
    }

    @Test
    void quotedNamesAreData() throws Exception {
        String mapping = MAPPING.replace("m:reference \"result\"", "m:reference \"['amount(?)']\"");
        assertEquals(Set.of(observation("3")), execute(mapping, "[{\"id\":4}]", """
                {"key":4,"amount(?)":3}
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {"$.items[?(@.key==1)]", "$.items.length()"})
    void rejectFiltersAndFunctions(String selector) throws Exception {
        String mapping = MAPPING.replace("$.items[*]", selector);
        assertThrows(IllegalArgumentException.class, () -> execute(mapping, "[{\"id\":1}]", """
                {"key":1,"result":42}
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[0]", "[-1]", "[*]"})
    void emptySelectionsDoNotJoin(String path) throws Exception {
        String mapping = MAPPING.replace("\"key\"", "\"key" + path + "\"").replace("\"id\"", "\"id" + path + "\"");
        assertEquals(Set.of(observation("kept")), execute(mapping, """
                [{"id":[]},{"id":[2]}]
                """, """
                {"key":[],"result":"absent"},{"key":[2],"result":"kept"}
                """));
    }

    @Test
    void emptySelectionsOmitTermsInReferencesAndTemplates() throws Exception {
        String rows = """
                {"key":4,"result":[]},{"key":4,"result":["kept"]}
                """;
        String reference = MAPPING.replace("m:reference \"result\"", "m:reference \"result[0]\"");
        String template = MAPPING.replace("m:reference \"result\"",
                "m:template \"v-{result[0]}\"; m:termType m:Literal");
        assertEquals(Set.of(observation("kept")), execute(reference, "[{\"id\":4}]", rows));
        assertEquals(Set.of(observation("v-kept")), execute(template, "[{\"id\":4}]", rows));
    }

    @Test
    void aBareFieldNameRequiresAnExistingMember() throws Exception {
        var output = Files.writeString(dir.resolve("out.json"), "previous");
        assertThrows(IllegalArgumentException.class, () -> execute("5", """
                {"key":5,"other":"typo"}
                """));
        assertEquals("previous", Files.readString(output));
    }

    @ParameterizedTest
    @ValueSource(strings = {"result", "key", "id", "template", "reifier"})
    void invalidReferencesFailEvenWithoutRows(String field) throws Exception {
        String mapping = switch (field) {
            case "template" -> MAPPING.replace("m:reference \"result\"", "m:template \"https://example.org/{values.length()}\"");
            case "reifier" -> MAPPING.replace("m:constant ex:report", "m:template \"https://example.org/{list.min()}\"");
            default -> MAPPING.replace("\"" + field + "\"", "\"list.length()\"");
        };
        var output = Files.writeString(dir.resolve("out.json"), "previous");
        assertThrows(IllegalArgumentException.class, () -> execute(mapping, "[]", ""));
        assertEquals("previous", Files.readString(output));
    }

    @ParameterizedTest
    @ValueSource(strings = {"result[", "$.result[*][", "$.result.", "result]", "result[1]zzz",
            "result[00]", "result[1,]", "result[bogus]", "result[1:2:3:4]", "$.result.[0]"})
    void malformedPathMustNotReturnItsPrefix(String invalid) throws Exception {
        String mapping = MAPPING.replace("\"result\"", "\"" + invalid + "\"");
        var output = Files.writeString(dir.resolve("out.json"), "previous");
        for (String rows : new String[]{"", "{\"key\":2,\"result\":[2,3]}"}) {
            assertThrows(IllegalArgumentException.class, () -> execute(mapping, "[{\"id\":2}]", rows));
            assertEquals("previous", Files.readString(output));
        }
    }

    @Test
    void iteratorMustBeComplete() throws Exception {
        var output = Files.writeString(dir.resolve("out.json"), "previous");
        String mapping = MAPPING.replace("$.items[*]", "$.items[*][");
        assertThrows(IllegalArgumentException.class, () -> execute(mapping, "[{\"id\":1}]", """
                {"key":1,"result":"ok"}
                """));
        assertEquals("previous", Files.readString(output));
    }

    @ParameterizedTest
    @ValueSource(strings = {"result[::2]", "result[2,0]", "result[::-2]", "$['result'][0, -1]"})
    void selectArrayMembers(String path) throws Exception {
        String mapping = MAPPING.replace("\"result\"", "\"" + path + "\"");
        assertEquals(Set.of(observation("a"), observation("c")), execute(mapping, "[{\"id\":1}]", """
                {"key":1,"result":["a","b","c"]}
                """));
    }

    @Test
    void recursiveSelectorsDoNotFlattenStructuredFields() throws Exception {
        String mapping = MAPPING.replace("\"result\"", "\"$..level\"");
        assertEquals(Set.of(observation("2"), observation("1.90")), execute(mapping, "[{\"id\":1}]", """
                {"key":1,"level":2,"children":[null,{"level":1.90}]}
                """));
        assertThrows(IllegalArgumentException.class, () -> execute(mapping, "[{\"id\":1}]", """
                {"key":1,"level":[1,2]}
                """));
    }

    @Test
    void optionalMemberAndNullParentSkipOnlyUnmatchedRows() throws Exception {
        var mapping = MAPPING.replace("\"result\"", "\"$.sensor.value\"");
        assertEquals(Set.of(observation("ok")), execute(mapping, "[{\"id\":8}]", """
                {"key":8},{"key":8,"sensor":null},{"key":8,"sensor":{"value":"ok"}}
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "object", "multiple"})
    void nullInOneKeyDoesNotHideAnInvalidSecondKey(String problem) throws Exception {
        String column = problem.equals("multiple") ? "batch[*]" : "batch";
        String field = switch (problem) {
            case "missing" -> "";
            case "object" -> ",\"batch\":{}";
            default -> ",\"batch\":[1,2]";
        };
        String other = problem.equals("multiple") ? ",\"batch\":[1]" : ",\"batch\":1";
        String first = "[m:parent \"key\"; m:child \"id\"]";
        String second = "[m:parent \"" + column + "\"; m:child \"" + column + "\"]";
        var output = Files.writeString(dir.resolve("out.json"), "previous");
        for (String pair : new String[]{first + ", " + second, second + ", " + first}) {
            String mapping = MAPPING.replace(first, pair);
            String parent = "{\"result\":5,\"key\":null" + field + "}";
            String child = "[{\"id\":null" + field + "}]";
            assertThrows(IllegalArgumentException.class, () -> execute(mapping, "[{\"id\":2" + other + "}]", parent));
            assertThrows(IllegalArgumentException.class, () -> execute(mapping, child, "{\"result\":5,\"key\":2" + other + "}"));
            assertThrows(IllegalArgumentException.class, () -> execute(mapping, "[]", parent));
            assertThrows(IllegalArgumentException.class, () -> execute(mapping, child, ""));
            assertEquals("previous", Files.readString(output));
        }
    }

    @Test
    void nullOrUnmatchedJoinDoesNotBypassRequiredReferences() throws Exception {
        var output = Files.writeString(dir.resolve("out.json"), "previous");
        String mapping = MAPPING.replace("m:constant ex:report", "m:template \"https://example.org/{owner}\"");
        assertThrows(IllegalArgumentException.class, () -> execute(mapping, "[{\"id\":3}]", "{\"key\":9,\"result\":5}"));
        assertThrows(IllegalArgumentException.class, () -> execute("null", "{\"key\":1}"));
        assertThrows(IllegalArgumentException.class, () -> execute("6", "{\"key\":1,\"result\":{}}"));
        assertEquals("previous", Files.readString(output));
    }

    @Test
    void nullJoinWithValidRemainingKeysSkipsOnlyIncompleteRows() throws Exception {
        String mapping = MAPPING.replace("m:joinCondition", "m:joinCondition [m:parent \"unit\"; m:child \"unit\"]; m:joinCondition");
        assertEquals(Set.of(observation("ok")), execute(mapping, """
                [{"id":null,"unit":1},{"id":4,"unit":2}]
                """, """
                {"key":null,"unit":1,"result":"skip"},{"key":4,"unit":2,"result":"ok"}
                """));
    }

    @Test
    void escapeOnlyTheMatchingQuoteInAName() {
        for (String invalid : new String[]{"$['a\\\"b']", "$[\"a\\'b\"]"}) {
            assertThrows(IllegalArgumentException.class, () -> new StructuralPath(invalid));
        }
        var fields = java.util.Map.of("a'b", 1, "a\"b", 2);
        assertEquals(java.util.List.of(1), new StructuralPath("$['a\\'b']").read(fields));
        assertEquals(java.util.List.of(2), new StructuralPath("$[\"a\\\"b\"]").read(fields));
    }
}
