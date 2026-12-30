package be.ugent.rml.rdf12;

import be.ugent.idlab.knows.dataio.record.Record;
import be.ugent.idlab.knows.dataio.record.RecordValue;
import be.ugent.rml.Executor;
import be.ugent.rml.NAMESPACES;
import be.ugent.rml.StrictMode;
import be.ugent.rml.cli.Main;
import be.ugent.rml.records.RecordsFactory;
import be.ugent.rml.store.RDF4JStore;
import be.ugent.rml.term.NamedNode;
import org.apache.jena.datatypes.BaseDatatype;
import org.apache.jena.datatypes.xsd.XSDDatatype;
import org.apache.jena.graph.Node;
import org.apache.jena.riot.RiotException;
import org.apache.jena.sparql.core.Quad;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.apache.jena.graph.NodeFactory.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeInputTest {
    @TempDir Path directory;

    private static final String PREFIXES = """
            @prefix rr: <http://www.w3.org/ns/r2rml#> .
            @prefix old: <http://semweb.mmlab.be/ns/rml#> .
            @prefix rml: <http://w3id.org/rml/> .
            @prefix ex: <https://example.org/> .
            """;
    private static final String SOURCE = """
            ex:source rml:source "items.csv"; rml:referenceFormulation rml:CSV.
            """;
    private static final String FACT = """
            ex:fact rml:logicalSource ex:source; rr:subjectMap [rr:template "https://example.org/i/{id}"];
                rr:predicateObjectMap [rr:predicate ex:p; rr:objectMap [rml:reference "value"]].
            """;
    private static final String QUOTE = """
            ex:report rml:logicalSource ex:source; rr:subjectMap [rml:starMap [rml:quotedTriplesMap ex:fact]].
            """;
    private static final String TABLE = """
            ex:rule rr:logicalTable [rr:tableName "items"]; rr:subject ex:s;
                rr:predicateObjectMap [rr:predicate ex:p; rr:objectMap [rr:column "value"]].
            """;
    private static final Node DEFAULT = Quad.defaultGraphNodeGenerated;
    private static final Node REIFIES = createURI(NAMESPACES.RDF + "reifies");

    private static Node ex(String suffix) {
        return createURI("https://example.org/" + suffix);
    }

    private RDF4JStore mapping(String body) throws Exception {
        var store = new RDF4JStore();
        store.read(JsonLd13Test.input(PREFIXES + body), "https://example.org/", RDFFormat.TURTLE);
        return store;
    }

    private Set<Quad> run(String body) throws Exception {
        return Executor.executeRdf12(mapping(body), directory.toString(), directory.toString(), null);
    }

    private void items(String csv) throws Exception {
        Files.writeString(directory.resolve("items.csv"), csv);
    }

    @ParameterizedTest
    @ValueSource(strings = {"rr:", "old:", "rml:"})
    void legacyExecutorRefusesEachNativeConstruct(String ns) throws Exception {
        var factory = new RecordsFactory(directory.toString(), directory.toString());
        for (String property : List.of("direction", "starMap", "quotedTriplesMap", "reifierMap",
                "assertedTriplesMap", "nonAssertedTriplesMap", "referenceFormulation")) {
            String object = property.equals("referenceFormulation") ? "<" + JsonLd13.PROFILE + ">" : "ex:o";
            var store = mapping(SOURCE + FACT + "ex:fact " + ns + property + " " + object + ".");
            var failure = assertThrows(IllegalArgumentException.class, () ->
                    new Executor(store, factory, null, StrictMode.BEST_EFFORT, null), ns + property);
            assertTrue(failure.getMessage().contains("--rdf12"));
        }
        for (String type : List.of("NonAssertedTriplesMap", "AssertedTriplesMap", "StarMap", "ReifierMap")) {
            var store = mapping(SOURCE + FACT + "ex:fact a " + ns + type + ".");
            var failure = assertThrows(IllegalArgumentException.class, () ->
                    new Executor(store, factory, null, StrictMode.BEST_EFFORT, null), ns + type);
            assertTrue(failure.getMessage().contains("--rdf12"));
        }
    }

    @Test
    void vocabularyIrisAsDataDoNotEnableAssertionControls() throws Exception {
        items("id,value\nA,x\n");
        String rule = """
                ex:fact a rr:TriplesMap; rml:logicalSource ex:source; rr:subjectMap [rr:constant ex:s];
                    rr:predicateObjectMap [a rr:PredicateObjectMap; rr:predicate rr:direction;
                        rr:object rml:NonAssertedTriplesMap].
                """;
        assertEquals(Set.of(new Quad(DEFAULT, ex("s"), createURI(NAMESPACES.RR + "direction"),
                createURI(NAMESPACES.RML2 + "NonAssertedTriplesMap"))), run(SOURCE + rule));
        var factory = new RecordsFactory(directory.toString(), directory.toString());
        var legacy = new Executor(mapping(SOURCE + rule), factory, null, StrictMode.BEST_EFFORT, null);
        var result = legacy.execute(List.of()).get(new NamedNode("rmlmapper://default.store"));
        assertEquals(1, result.size());
        assertTrue(result.contains(new NamedNode(ex("s").getURI()), new NamedNode(NAMESPACES.RR + "direction"),
                new NamedNode(NAMESPACES.RML2 + "NonAssertedTriplesMap")));
    }

    @Test
    void legacyCliDoesNotAssertOrDropDirection() throws Exception {
        items("id,value\nA,hello\n");
        Path output = directory.resolve("result.nq");
        Path file = directory.resolve("map.ttl");
        String other = FACT.replace("ex:fact", "ex:other").replace("ex:p", "ex:q");
        for (String rule : List.of(FACT + "ex:fact a old:NonAssertedTriplesMap.",
                FACT + other + "ex:fact a rml:NonAssertedTriplesMap.",
                FACT.replace("\"value\"", "\"value\"; rr:language \"en\"; rr:direction \"ltr\""))) {
            Files.writeString(output, "previous");
            Files.writeString(file, PREFIXES + SOURCE + rule);
            var error = assertThrows(IllegalArgumentException.class, () -> Main.run(
                    new String[]{"-m", file.toString(), "-o", output.toString()}, directory.toString()));
            assertTrue(error.getMessage().contains("--rdf12"));
            assertEquals("previous", Files.readString(output));
        }
        assertEquals(Set.of(new Quad(DEFAULT, ex("i/A"), ex("q"), createLiteralString("hello"))),
                run(SOURCE + FACT + other + "ex:fact a rml:NonAssertedTriplesMap."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ex:fact rml:type rml:NonAssertedTriplesMap.", "ex:fact rr:type \"map\".",
            "ex:fact old:type old:AssertedTriplesMap.", "ex:fact a \"text\".", "ex:fact a [].",
            "ex:source a rr:NonAssertedTriplesMap.", "ex:fact a rml:StarMap.", "ex:fact a rr:SubjectMap.",
            "ex:fact a rr:AssertedTriplesMap, rml:NonAssertedTriplesMap."})
    void malformedOrMisplacedMappingTypesFail(String declaration) throws Exception {
        items("id,value\nA,hello\n");
        assertThrows(IllegalArgumentException.class, () -> run(SOURCE + FACT + declaration));
    }

    @Test
    void explicitAssertionCannotOverrideNonAssertedType() throws Exception {
        items("id,value\nA,hello\n");
        String intrinsic = SOURCE + FACT + "ex:fact a rr:TriplesMap, rml:NonAssertedTriplesMap.\n";
        String marked = QUOTE.replace("ex:fact]", "ex:fact; rr:assertedTriplesMap ex:fact]");
        assertThrows(IllegalArgumentException.class, () -> run(intrinsic + marked));
        assertThrows(IllegalArgumentException.class, () -> run(marked + intrinsic));
        assertEquals(1, run(intrinsic + QUOTE).size());
        String suppressed = QUOTE.replace("ex:fact]", "ex:fact; old:nonAssertedTriplesMap ex:fact]");
        String other = marked.replace("ex:report", "ex:other");
        assertEquals(3, run(SOURCE + FACT + QUOTE + other).size());
        assertThrows(IllegalArgumentException.class, () -> run(SOURCE + FACT + suppressed + other));
        assertThrows(IllegalArgumentException.class, () -> run(SOURCE + FACT + other + suppressed));
        assertThrows(IllegalArgumentException.class, () -> run(SOURCE + FACT +
                marked.replace("ex:fact]", "ex:fact; rml:nonAssertedTriplesMap ex:fact]")));
    }

    @Test
    void profileChecksOriginalBytesBeforeOpeningDestination() throws Exception {
        String doc = JsonLd13Test.item("{\"@id\":\"urn:test:o\"}");
        String full = doc + " ".repeat(1_048_576 - doc.length());
        String source = SOURCE.replace("items.csv", "input.json").replace("rml:CSV", "<" + JsonLd13.PROFILE + ">");
        String rule = FACT.replace("{id}", "A").replace("\"value\"", "\"object\"");
        Files.writeString(directory.resolve("copy.ttl"), PREFIXES + source + rule);
        Path input = directory.resolve("input.json");
        Path output = directory.resolve("out.nq");
        String[] args = {"--rdf12", "-m", "copy.ttl", "-o", "out.nq"};
        Files.writeString(input, full);
        Main.run(args, directory.toString());
        assertEquals("<https://example.org/i/A> <https://example.org/p> <urn:test:o> .",
                Files.readString(output).strip());
        for (var sample : List.of(Map.entry("ENCODING", ("\ufeff" + doc).getBytes(UTF_8)),
                Map.entry("ENCODING", ("\ufeff" + full).getBytes(UTF_8)),
                Map.entry("LIMIT", (full + " ").getBytes(UTF_8)),
                Map.entry("ENCODING", new byte[]{'{', (byte) 0xc3, (byte) 0x28, '}'}),
                Map.entry("JSON", doc.substring(0, doc.length() - 1).getBytes(UTF_8)))) {
            Files.write(input, sample.getValue());
            Files.writeString(output, "previous");
            var error = assertThrows(RiotException.class, () -> Main.run(args, directory.toString()));
            assertEquals("JSONLD13-V1 " + sample.getKey() + " doc#", error.getMessage());
            assertEquals("previous", Files.readString(output));
        }
    }

    @Test
    void csvPreservesExactHeadersAndQuotedFields() throws Exception {
        items("\ufeffid,ID,value,VALUE,\"\"\"value\"\"\"\r\n07,X,\" a,\"\"b\"\"\r\nc \",west,middle\r\n");
        var subject = ex("i/07");
        assertEquals(Set.of(new Quad(DEFAULT, subject, ex("p"), createLiteralString(" a,\"b\"\r\nc "))),
                run(SOURCE + FACT));
        assertEquals(Set.of(new Quad(DEFAULT, subject, ex("p"), createLiteralString("west"))),
                run(SOURCE + FACT.replace("\"value\"", "\"VALUE\"")));
        assertEquals(Set.of(new Quad(DEFAULT, subject, ex("p"), createLiteralString("middle"))),
                run(SOURCE + FACT.replace("\"value\"", "\"\\\"value\\\"\"")));
    }

    @Test
    void compositeJoinsUseExactNamesOnBothSides() throws Exception {
        items("id,ID,value,VALUE,area,AREA\nA,Z,007,7,north,south\nA,Y,008,8,north,south\n");
        Path requests = directory.resolve("requests.csv");
        Files.writeString(requests, "key,KEY,where,WHERE\nA,Z,north,east\nA,Z,south,north\n");
        String rules = SOURCE + FACT + """
                ex:notes rml:logicalSource [rml:source "requests.csv"; rml:referenceFormulation rml:CSV];
                    rr:subjectMap [rml:starMap [rml:quotedTriplesMap ex:fact; rml:nonAssertedTriplesMap ex:fact;
                        rml:reifierMap [rr:template "https://example.org/n/{key}"];
                        rr:joinCondition [rr:child "key"; rr:parent "id"], [rr:child "where"; rr:parent "area"]]];
                    rr:predicateObjectMap [rr:predicate ex:at; rr:objectMap [rml:reference "where"]].
                """;
        Node owner = ex("n/A");
        assertEquals(Set.of(
                new Quad(DEFAULT, owner, REIFIES, createTripleTerm(ex("i/A"), ex("p"), createLiteralString("007"))),
                new Quad(DEFAULT, owner, REIFIES, createTripleTerm(ex("i/A"), ex("p"), createLiteralString("008"))),
                new Quad(DEFAULT, owner, ex("at"), createLiteralString("north"))), run(rules));
        Files.writeString(requests, "key,KEY,where,WHERE\n");
        assertTrue(run(rules).isEmpty());
        for (String name : List.of("where", "area", "value", "id", "key")) {
            assertThrows(IllegalArgumentException.class, () -> run(rules.replace(name, "missing")), name);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "id,value,value\nA,x,y\n", "id,,value\nA,y,x\n", "id,VALUE\nA,x\n",
            "id,VALUE\n", "id,value\nA,x\nB\n", "id,value\nA,x,y\n", "id,value\nA,\"open\n",
            "id,value\nA,\"closed\"junk\n", "id,value\nA,no\"quote\n", "id,value\nA,\"end\" \n"})
    void invalidCsvNeverReplacesOutput(String text) throws Exception {
        items(text);
        Files.writeString(directory.resolve("map.ttl"), PREFIXES + SOURCE + FACT);
        Path output = Files.writeString(directory.resolve("out.json"), "previous");
        assertThrows(IllegalArgumentException.class, () -> Main.run(
                new String[]{"--rdf12", "-m", "map.ttl", "-s", "jsonld13", "-o", "out.json"}, directory.toString()));
        assertEquals("previous", Files.readString(output));
    }

    @Test
    void iriTemplateEscapesOnlySubstitutionsAndPreservesReifierIdentity() throws Exception {
        items("id,value\nkey~9,01\n");
        String rule = SOURCE + FACT + QUOTE;
        var expected = run(rule.replace("rr:template \"https://example.org/i/{id}\"",
                "rr:constant <https://example.org/i/key~9>"));
        assertEquals(1, expected.size());
        assertEquals(expected, run(rule));
        items("id,value\ncafé_~.-+ /%*?#漢🌿\ue000,01\n");
        assertEquals(Set.of(new Quad(DEFAULT, ex("i/%2f/café_~.-%2B%20%2F%25%2A%3F%23漢🌿%EE%80%80"),
                        ex("p"), createLiteralString("01"))),
                run(SOURCE + FACT.replace("i/{id}", "i/%2f/{id}")));
    }

    private Set<Quad> table(String rule, Object value) throws Exception {
        Record row = new Record() {
            @Override public RecordValue get(String name) { return RecordValue.ok(value); }
        };
        return Rdf12Executor.execute(mapping(rule), null, null, null,
                Map.of("items", List.of(row)), Map.of(), Map.of());
    }

    @Test
    void structuredTableFieldsCannotBecomeJavaDisplayStrings() {
        assertThrows(IllegalArgumentException.class, () -> table(TABLE, Map.of("x", "y")));
        assertThrows(IllegalArgumentException.class, () -> table(TABLE, new Object[]{"x"}));
    }

    @Test
    void tableNodeMustMatchDeclaredFields() throws Exception {
        Node directed = createLiteralDirLang("hello", "en", "rtl");
        String language = TABLE.replace("\"value\"", "\"value\"; rr:language \"en\"; rml:direction \"rtl\"");
        var expected = Set.of(new Quad(DEFAULT, ex("s"), ex("p"), directed));
        assertEquals(expected, table(language, "hello"));
        assertEquals(expected, table(language, directed));
        assertEquals(expected, table(TABLE, directed));
        for (Node node : List.of(ex("text"), createLiteralString("hello"), createLiteralLang("hello", "en"),
                createLiteralDirLang("hello", "fr", "rtl"), createLiteralDirLang("hello", "en", "ltr"))) {
            assertThrows(IllegalArgumentException.class, () -> table(language, node));
        }
        for (String field : List.of("rr:termType rr:IRI", "rr:termType rr:BlankNode", "rr:datatype ex:unit")) {
            String rule = TABLE.replace("\"value\"", "\"value\"; " + field);
            assertThrows(IllegalArgumentException.class, () -> table(rule, createLiteralString("hello")));
        }
        String iri = TABLE.replace("\"value\"", "\"value\"; rr:termType rr:IRI");
        assertEquals(Set.of(new Quad(DEFAULT, ex("s"), ex("p"), ex("o"))), table(iri, ex("o")));
        Node number = createLiteralDT("007", XSDDatatype.XSDinteger);
        String typed = TABLE.replace("\"value\"", "\"value\"; rr:datatype <" + NAMESPACES.XSD + "integer>");
        var result = table(typed, number);
        assertEquals(Set.of(new Quad(DEFAULT, ex("s"), ex("p"), number)), result);
        assertEquals("007", result.iterator().next().getObject().getLiteralLexicalForm());
    }

    @Test
    void nativeTableNodesAreCheckedRecursivelyBeforeSerialization() throws Exception {
        Node s = ex("s"), p = ex("p"), text = createLiteralString("text");
        Node valid = createTripleTerm(s, p, createTripleTerm(s, p, createLiteralDirLang("ok", "en", "ltr")));
        assertEquals(Set.of(new Quad(DEFAULT, s, p, valid)), table(TABLE, valid));
        for (Node invalid : List.of(createURI("relative"), createURI("https://example.org/bad%z"),
                createVariable("name"), Node.ANY, createLiteralString("\ud800"),
                createLiteralDT("42", new BaseDatatype("relative")), createLiteralLang("bad", "sl-rozaj-rozaj"),
                createTripleTerm(text, p, s), createTripleTerm(s, createBlankNode(), s),
                createTripleTerm(s, createURI("relative"), text), createTripleTerm(createURI("relative"), p, text),
                createTripleTerm(s, p, createVariable("name")), createTripleTerm(s, p, createURI("relative")),
                createTripleTerm(s, p, createTripleTerm(s, text, s)), createTripleTerm(valid, p, s))) {
            assertThrows(IllegalArgumentException.class, () -> table(TABLE, invalid));
        }
        String graph = TABLE.replace("rr:subject ex:s", "rr:subjectMap [rr:constant ex:s; rr:graphMap [rr:column \"graph\"]]");
        assertThrows(IllegalArgumentException.class, () -> table(graph, DEFAULT));
        String template = TABLE.replace("rr:column \"value\"", "rr:template \"https://example.org/{value}\"");
        assertThrows(IllegalArgumentException.class, () -> table(template, createURI("relative")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sub/", "https://example.org/base#section", "urn:example:base"})
    void profileBaseErrorsMatchTheReader(String base) throws Exception {
        String doc = JsonLd13Test.item("{\"@id\":\"urn:test:o\"}");
        String source = SOURCE.replace("items.csv", "input.json").replace("rml:CSV", "<" + JsonLd13.PROFILE + ">");
        String rule = FACT.replace("{id}", "A").replace("\"value\"", "\"object\"");
        Files.writeString(directory.resolve("copy.ttl"), PREFIXES + source + rule);
        Files.writeString(directory.resolve("input.json"), doc);
        Path output = Files.writeString(directory.resolve("out.nq"), "previous");
        String[] args = {"--rdf12", "-m", "copy.ttl", "-b", base, "-o", "out.nq"};
        var err = assertThrows(RiotException.class, () -> Main.run(args, directory.toString()));
        assertEquals("JSONLD13-V1 BASE api#", err.getMessage());
        assertEquals("previous", Files.readString(output));
    }
}
