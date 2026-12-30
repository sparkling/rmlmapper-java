package be.ugent.rml.rdf12;

import be.ugent.idlab.knows.dataio.record.Record;
import be.ugent.idlab.knows.dataio.record.RecordValue;
import be.ugent.rml.Executor;
import be.ugent.rml.NAMESPACES;
import be.ugent.rml.cli.Main;
import be.ugent.rml.store.RDF4JStore;
import org.apache.jena.graph.Node;
import org.apache.jena.query.DatasetFactory;
import org.apache.jena.query.QueryExecution;
import org.apache.jena.sparql.core.Quad;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import static org.apache.jena.graph.NodeFactory.*;
import static org.junit.jupiter.api.Assertions.*;

class Rdf12ExecutorTest {
    @TempDir Path directory;
    private static final String EX = "https://example.org/";
    private static final String PREFIXES = """
            @prefix rr: <http://www.w3.org/ns/r2rml#> .
            @prefix rml: <http://semweb.mmlab.be/ns/rml#> .
            @prefix ql: <http://semweb.mmlab.be/ns/ql#> .
            @prefix ex: <https://example.org/> .
            """;
    private static final String SOURCE = """
            ex:rows rml:source "readings.csv"; rml:referenceFormulation ql:CSV .
            """;
    private static final String READING = """
            ex:reading rml:logicalSource ex:rows;
                rr:subjectMap [rr:template "https://example.org/meter/{id}"];
                rr:predicateObjectMap [rr:predicate ex:level; rr:objectMap [rml:reference "v"]].
            """;
    private static final String OWNER = """
            ex:account rml:logicalSource ex:rows;
                rr:subjectMap [rml:starMap [rml:quotedTriplesMap ex:reading;
                    rml:nonAssertedTriplesMap ex:reading]].
            """;
    private static final String COPY = """
            @prefix rml: <http://w3id.org/rml/> .
            <urn:test:copy> rml:logicalSource [rml:source "in.json";
                rml:referenceFormulation <urn:example:jena:jsonld13:v1>];
                rml:subjectMap [rml:reference "subject"; rml:graphMap [rml:reference "graph"]];
                rml:predicateObjectMap [rml:predicateMap [rml:reference "predicate"];
                    rml:objectMap [rml:reference "object"]].
            """;
    private static final Node REIFIES = createURI(NAMESPACES.RDF + "reifies");
    private static final Node DEFAULT = Quad.defaultGraphNodeGenerated;

    private static Node ex(String suffix) { return createURI(EX + suffix); }

    private static Node reading(String id, String value) {
        return createTripleTerm(ex("meter/" + id), ex("level"), createLiteralString(value));
    }

    private RDF4JStore mapping(String text) throws Exception {
        var store = new RDF4JStore();
        store.read(JsonLd13Test.input(PREFIXES + text), EX, RDFFormat.TURTLE);
        return store;
    }

    private Set<Quad> run(String text) throws Exception {
        return Executor.executeRdf12(mapping(text), directory.toString(), directory.toString(), null);
    }

    private void readings(String values) throws Exception {
        Files.writeString(directory.resolve("readings.csv"), "id,v\n" + values);
    }

    @Test
    void distinctDeclarationsSamePropositionAndDuplicateRows() throws Exception {
        readings("A,003\nA,003\n");
        String other = OWNER.replace("ex:account", "ex:second");
        String mapping = SOURCE + READING + OWNER + other;
        var result = run(mapping);
        assertEquals(2, result.size());
        assertEquals(result, run(SOURCE + other + READING + OWNER));
        var subjects = result.stream().map(Quad::getSubject).collect(Collectors.toSet());
        assertEquals(2, subjects.size());
        for (Node id : subjects) {
            assertTrue(id.isURI());
            assertTrue(result.contains(new Quad(DEFAULT, id, REIFIES, reading("A", "003"))));
        }
        // Compare projected bindings as a bag. Projecting the owner away must preserve multiplicity.
        var dataset = DatasetFactory.create();
        result.forEach(dataset.asDatasetGraph()::add);
        try (var query = QueryExecution.create("SELECT ?term WHERE { ?owner <" + REIFIES.getURI() + "> ?term }", dataset)) {
            var rows = query.execSelect();
            var values = new ArrayList<Node>();
            while (rows.hasNext()) values.add(rows.next().get("term").asNode());
            assertEquals(List.of(reading("A", "003"), reading("A", "003")), values);
        }
    }

    @Test
    void independentAssertionAndObjectOnlyNesting() throws Exception {
        readings("A,001\n");
        String middle = """
                ex:middle rml:logicalSource ex:rows; rr:subject ex:probe;
                    rr:predicateObjectMap [rr:predicate ex:cites; rr:objectMap [rml:starMap [
                        rml:quotedTriplesMap ex:reading; rml:nonAssertedTriplesMap ex:reading]]].
                """;
        String top = """
                ex:top rml:logicalSource ex:rows; rr:subject ex:lab;
                    rr:predicateObjectMap [rr:predicate ex:reports; rr:objectMap [rml:starMap [
                        rml:quotedTriplesMap ex:middle; rml:nonAssertedTriplesMap ex:middle]]].
                """;
        Node leaf = reading("A", "001");
        Node term = createTripleTerm(ex("probe"), ex("cites"), leaf);
        var nested = new Quad(DEFAULT, ex("lab"), ex("reports"), term);
        String text = SOURCE + READING + middle + top;
        assertEquals(Set.of(nested), run(text));
        String unmarked = text.replace("; rml:nonAssertedTriplesMap ex:middle", "");
        assertEquals(Set.of(nested), run(unmarked));
        String asserted = text.replace("nonAssertedTriplesMap ex:middle", "assertedTriplesMap ex:middle");
        assertEquals(Set.of(nested, new Quad(DEFAULT, term.getTriple())), run(asserted));
        String both = asserted.replace("nonAssertedTriplesMap ex:reading", "assertedTriplesMap ex:reading");
        assertEquals(Set.of(nested, new Quad(DEFAULT, term.getTriple()), new Quad(DEFAULT, leaf.getTriple())), run(both));
    }

    @Test
    void explicitReifierCanCoverMoreThanOneTripleInNamedGraphs() throws Exception {
        readings("A,1\nA,2\nA,1\n");
        String rule = """
                ex:agent rml:logicalSource ex:rows;
                    rr:subjectMap [rr:graph ex:archive; rml:starMap [rml:quotedTriplesMap ex:reading;
                        rml:nonAssertedTriplesMap ex:reading; rml:reifierMap [rr:constant ex:log]]];
                    rr:predicateObjectMap [rr:predicate ex:by; rr:object ex:operator;
                        rr:graph ex:directory, ex:archive].
                """;
        assertEquals(Set.of(
                new Quad(ex("archive"), ex("log"), REIFIES, reading("A", "1")),
                new Quad(ex("archive"), ex("log"), REIFIES, reading("A", "2")),
                new Quad(ex("archive"), ex("log"), ex("by"), ex("operator")),
                new Quad(ex("directory"), ex("log"), ex("by"), ex("operator"))),
                run(SOURCE + READING + rule));
    }

    @Test
    void compositeJoinRejectsPartialMatchesAndRetainsAllMatchingParents() throws Exception {
        readings("A,1\nA,2\nB,3\nA,1\n");
        Files.writeString(directory.resolve("notes.csv"), "key,value,tag\nA,1,yes\nA,3,no\nB,3,other\n");
        String note = """
                ex:note rml:logicalSource [rml:source "notes.csv"; rml:referenceFormulation ql:CSV];
                    rr:subjectMap [rml:starMap [rml:quotedTriplesMap ex:reading;
                        rml:nonAssertedTriplesMap ex:reading;
                        rr:joinCondition [rr:parent "id"; rr:child "key"], [rr:parent "v"; rr:child "value"];
                        rml:reifierMap [rr:template "https://example.org/log/{tag}"]]];
                    rr:predicateObjectMap [rr:predicate ex:via; rr:object ex:desk].
                """;
        assertEquals(Set.of(
                new Quad(DEFAULT, ex("log/yes"), REIFIES, reading("A", "1")),
                new Quad(DEFAULT, ex("log/yes"), ex("via"), ex("desk")),
                new Quad(DEFAULT, ex("log/other"), REIFIES, reading("B", "3")),
                new Quad(DEFAULT, ex("log/other"), ex("via"), ex("desk"))),
                run(SOURCE + READING + note));
        String direct = """
                ex:note rml:logicalSource [rml:source "notes.csv"; rml:referenceFormulation ql:CSV];
                    rr:subject ex:log; rr:predicateObjectMap [rr:predicate ex:cites;
                     rr:objectMap [rml:starMap [rml:quotedTriplesMap ex:reading;
                        rml:nonAssertedTriplesMap ex:reading; rr:joinCondition [rr:parent "id"; rr:child "key"]]]].
                """;
        assertEquals(Set.of(
                new Quad(DEFAULT, ex("log"), ex("cites"), reading("A", "1")),
                new Quad(DEFAULT, ex("log"), ex("cites"), reading("A", "2")),
                new Quad(DEFAULT, ex("log"), ex("cites"), reading("B", "3"))),
                run(SOURCE + READING + direct));
    }

    @Test
    void identityUsesRenderedTermsAndAllLiteralFields() throws Exception {
        readings("A B,urn:test:z\n");
        String text = SOURCE + READING + OWNER;
        String marker = "rml:reference \"v\"";
        var variants = List.of(text, text.replace("meter/", "station/"), text.replace("ex:level", "ex:Level"),
                text.replace(marker, marker + "; rr:termType rr:IRI"),
                text.replace(marker, marker + "; rr:termType rr:BlankNode"),
                text.replace(marker, marker + "; rr:datatype ex:custom"),
                text.replace(marker, marker + "; rr:language \"fr\""),
                text.replace(marker, marker + "; rr:language \"en\""),
                text.replace(marker, marker + "; rr:language \"en\"; rml:direction \"ltr\""),
                text.replace(marker, marker + "; rr:language \"en\"; rml:direction \"rtl\""));
        Set<Node> reifiers = new HashSet<>();
        Set<Node> objects = new HashSet<>();
        for (String mapping : variants) {
            var rows = run(mapping);
            assertEquals(1, rows.size());
            var quad = rows.iterator().next();
            assertTrue(reifiers.add(quad.getSubject()));
            assertTrue(objects.add(quad.getObject()));
        }
        assertEquals(run(text), run(text.replace(marker, "rr:constant \"urn:test:z\"")));
        assertTrue(objects.contains(reading("A%20B", "urn:test:z")));
    }

    @Test
    void realRmlReferencesPreserveDatasetAndCanChangePredicates() throws Exception {
        String value = JsonLd13Test.triple("{\"@value\":\"hola\",\"@language\":\"es\",\"@direction\":\"ltr\"}");
        String input = JsonLd13Test.item(value).replace("urn:test:s", "_:b00000");
        input = input.substring(0, input.length() - 2)
                + ",{\"@id\":\"_:b00000\",\"@graph\":[{\"@id\":\"urn:test:t\",\"urn:test:q\":[{\"@id\":\"_:b00000\"}]}]}]}";
        Files.writeString(directory.resolve("in.json"), input);
        Files.writeString(directory.resolve("copy.ttl"), COPY);
        Main.run(new String[]{"--rdf12", "-m", "copy.ttl", "-s", "jsonld13", "-o", "copy.json"}, directory.toString());
        assertEquals(input, Files.readString(directory.resolve("copy.json")));
        var rewritten = run(COPY.replace("rml:predicateMap [rml:reference \"predicate\"]", "rml:predicate ex:new"));
        assertEquals(2, rewritten.size());
        assertTrue(rewritten.stream().allMatch(q -> q.getPredicate().equals(ex("new"))));
        Main.run(new String[]{"--rdf12", "-m", "copy.ttl", "-o", "copy.nq"}, directory.toString());
        String nq = Files.readString(directory.resolve("copy.nq"));
        assertTrue(nq.contains("<<( <urn:test:t> <urn:test:q> \"hola\"@es--ltr )>>"));
        assertEquals(2, nq.lines().count());
    }

    @Test
    void logicalTableRowsAndBlankReifier() throws Exception {
        Record row = new Record() {
            @Override public RecordValue get(String name) {
                return switch (name) {
                    case "id" -> RecordValue.ok("B");
                    case "v" -> RecordValue.ok("06");
                    default -> RecordValue.notFound(name);
                };
            }
        };
        String text = (READING + OWNER).replace("rml:logicalSource ex:rows", "rr:logicalTable [rr:tableName \"meters\"]")
                .replace("rml:nonAssertedTriplesMap ex:reading",
                        "rml:nonAssertedTriplesMap ex:reading; rml:reifierMap [rr:column \"id\";rr:termType rr:BlankNode]");
        var result = Rdf12Executor.execute(mapping(text), null, null, null, Map.of("meters", List.of(row)), Map.of(), Map.of());
        assertEquals(1, result.size());
        var quad = result.iterator().next();
        assertTrue(quad.getSubject().isBlank());
        assertEquals(reading("B", "06"), quad.getObject());
    }

    @Test
    void invalidLateRowLeavesDestinationUnchanged() throws Exception {
        Files.writeString(directory.resolve("in.json"), JsonLd13Test.item("{\"@id\":\"urn:test:q\"},{\"@value\":7}"));
        Files.writeString(directory.resolve("copy.ttl"), COPY);
        Path output = Files.writeString(directory.resolve("out.nq"), "previous");
        assertThrows(org.apache.jena.riot.RiotException.class, () -> Main.run(
                new String[]{"--rdf12", "-m", "copy.ttl", "-o", "out.nq"}, directory.toString()));
        assertEquals("previous", Files.readString(output));
        assertThrows(IllegalArgumentException.class, () -> Main.run(
                new String[]{"--rdf12", "-m", "copy.ttl", "-s", "turtle"}, directory.toString()));
        assertThrows(IllegalArgumentException.class, () -> Main.run(
                new String[]{"-m", "copy.ttl", "-s", "jsonld13"}, directory.toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rr:subjectMap [rml:starMap []]",
            "rr:subjectMap [rml:starMap [rml:quotedTriplesMap ex:absent]]",
            "rr:subjectMap [rml:starMap [rml:quotedTriplesMap ex:reading; rml:nonAssertedTriplesMap ex:other]]",
            "rr:subjectMap [rml:starMap [rml:quotedTriplesMap ex:reading; rml:reifierMap [rr:constant \"bad\"]]]",
            "rr:subjectMap [rml:starMap [rml:quotedTriplesMap ex:reading; rml:reifierMap [rr:termType rr:Literal;rr:column \"id\"]]]",
            "rr:subjectMap [rml:starMap [rml:quotedTriplesMap ex:reading];rr:constant ex:a]",
            "rr:subject ex:a;rr:predicateObjectMap [rr:predicateMap [rml:starMap [rml:quotedTriplesMap ex:reading]];rr:object ex:o]",
            "rr:subject ex:a;rr:predicateObjectMap [rr:predicate ex:p;rr:object ex:o;rr:graphMap [rml:starMap [rml:quotedTriplesMap ex:reading]]]",
            "rr:subject ex:a;rr:predicateObjectMap [rr:predicate ex:p;rr:objectMap [rml:starMap [rml:quotedTriplesMap ex:reading;rml:reifierMap [rr:constant ex:no]]]]",
            "rr:subject ex:a;rr:predicateObjectMap [rr:predicate ex:p;rr:objectMap [rml:starMap [rml:quotedTriplesMap ex:bad]]]",
            "rr:subject ex:a;rr:predicateObjectMap [rr:predicate ex:p;rr:objectMap [rr:column \"v\";rml:direction \"rtl\"]]",
            "rr:subject ex:a;rr:predicateObjectMap [rr:predicate ex:p;rr:objectMap [rr:template \"https://example.org/{x\"]]"
    })
    void failAtMappingLoadEvenWithoutSourceFiles(String body) {
        assertThrows(IllegalArgumentException.class, () ->
                run(SOURCE + READING + "ex:bad rml:logicalSource ex:rows; " + body + "."));
    }

    @Test
    void rejectsInvalidTargetsAndMissingJoinsAtLoad() {
        String text = SOURCE + READING + OWNER;
        assertThrows(IllegalArgumentException.class, () -> run(text.replace("rr:predicate ex:level", "rr:predicate ex:level, ex:y")));
        assertThrows(IllegalArgumentException.class, () -> run(text.replace("ex:account rml:logicalSource ex:rows",
                "ex:account rml:logicalSource [rml:source \"other.csv\";rml:referenceFormulation ql:CSV]")));
        assertThrows(IllegalArgumentException.class, () -> run(text.replace("rr:template \"https://example.org/meter/{id}\"",
                "rml:starMap [rml:quotedTriplesMap ex:account]")));
    }

    @Test
    void datasetTermsCanBeQuotedAndJoinedWithoutStringConversion() throws Exception {
        String facts = JsonLd13Test.item(JsonLd13Test.triple("{\"@value\":\"x\",\"@language\":\"en\",\"@direction\":\"rtl\"}"));
        Files.writeString(directory.resolve("facts.json"), facts);
        Files.writeString(directory.resolve("notes.json"), JsonLd13Test.item("{\"@id\":\"urn:test:owner\"}"));
        String mapping = """
                ex:facts rml:logicalSource [rml:source "facts.json";
                    rml:referenceFormulation <urn:example:jena:jsonld13:v1>];
                    rr:subjectMap [rml:reference "subject"];
                    rr:predicateObjectMap [rr:predicateMap [rml:reference "predicate"];
                        rr:objectMap [rml:reference "object"]].
                ex:owners rml:logicalSource [rml:source "notes.json";
                    rml:referenceFormulation <urn:example:jena:jsonld13:v1>];
                    rr:subjectMap [rml:starMap [
                        rml:quotedTriplesMap ex:facts; rml:nonAssertedTriplesMap ex:facts;
                        rml:reifierMap [rml:reference "object"];
                        rr:joinCondition [rr:child "subject"; rr:parent "subject"]]].
                """;
        Node inner = createTripleTerm(createURI("urn:test:t"), createURI("urn:test:q"),
                createLiteralDirLang("x", "en", "rtl"));
        Node outer = createTripleTerm(createURI("urn:test:s"), createURI("urn:test:p"), inner);
        assertEquals(Set.of(new Quad(DEFAULT, createURI("urn:test:owner"), REIFIES, outer)), run(mapping));
        Files.writeString(directory.resolve("notes.json"),
                JsonLd13Test.item("{\"@id\":\"urn:test:owner\"}").replace("urn:test:s", "urn:test:absent"));
        assertTrue(run(mapping).isEmpty());
        Files.writeString(directory.resolve("notes.json"), facts);
        assertThrows(IllegalArgumentException.class, () -> run(mapping));
    }

    @Test
    void jsonPathAndCsvMappingsProduceSameQuads() throws Exception {
        readings("a,011\nb,001\n");
        Files.writeString(directory.resolve("rows.json"), """
                [{"id":"a","v":"011"},{"id":"b","v":"001"}]
                """);
        String json = SOURCE.replace("readings.csv", "rows.json")
                .replace("ql:CSV", "ql:JSONPath; rml:iterator \"$[*]\"");
        Set<Quad> csv = run(SOURCE + READING + OWNER);
        assertEquals(2, csv.size());
        assertEquals(csv, run(json + READING + OWNER));
        assertThrows(IllegalArgumentException.class, () -> run(SOURCE + READING.replace("\"v\"", "\"absent\"") + OWNER));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[{\"id\":\"a\",\"v\":\"011\",\"v\":\"110\"}]",
            "[{\"id\":\"a\",\"v\":\"011\"}] []",
            "[{\"id\":\"a\",\"v\":\"011\"}, {\"id\":\"b\",\"v\":\"0\",\"\\u0076\":\"1\"}]"
    })
    void ambiguousJsonPathSourceDoesNotReplaceOutput(String content) throws Exception {
        String source = SOURCE.replace("readings.csv", "rows.json")
                .replace("ql:CSV", "ql:JSONPath; rml:iterator \"$[*]\"");
        Files.writeString(directory.resolve("map.ttl"), PREFIXES + source + READING);
        Files.writeString(directory.resolve("rows.json"), content);
        var output = Files.writeString(directory.resolve("out.nq"), "previous");
        String[] args = {"--rdf12", "-m", "map.ttl", "-o", "out.nq"};
        assertThrows(java.io.IOException.class, () -> Main.run(args, directory.toString()));
        assertEquals("previous", Files.readString(output));
    }

    @Test
    void explicitAssertionTypesAndOverlappingMaps() throws Exception {
        readings("a,1\na,1\n");
        String a = READING.replace("ex:reading rml:", "ex:reading a rml:NonAssertedTriplesMap; rml:");
        String b = OWNER.replace(";\n        rml:nonAssertedTriplesMap ex:reading", "");
        assertFalse(b.contains("nonAssertedTriplesMap"));
        assertEquals(1, run(SOURCE + a + b).size());
        String same = READING.replace("ex:reading", "ex:duplicate");
        var q = new Quad(DEFAULT, reading("a", "1").getTriple());
        assertEquals(Set.of(q), run(SOURCE + READING + same));
        assertEquals(2, run(SOURCE + a.replace("NonAsserted", "Asserted") + b).size());
        assertThrows(IllegalArgumentException.class, () -> run(SOURCE + a.replace("NonAsserted", "Asserted") + OWNER));
        assertThrows(IllegalArgumentException.class, () -> run(SOURCE +
                a.replace("rml:NonAssertedTriplesMap", "rml:NonAssertedTriplesMap, rml:AssertedTriplesMap") + OWNER));
    }

    @Test
    void optInIsExplicitAndDefaultPathRefusesNativeFeatures() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> Main.run(new String[]{"--rdf", "-m", "missing.ttl"}, directory.toString()));
        var factory = new be.ugent.rml.records.RecordsFactory(directory.toString(), directory.toString());
        for (String text : List.of(SOURCE + READING + OWNER, COPY)) {
            var model = mapping(text);
            assertThrows(IllegalArgumentException.class, () ->
                    new Executor(model, factory, null, be.ugent.rml.StrictMode.STRICT, null));
        }
    }

    @Test
    void mixedSourceJoinPreservesTermKind() throws Exception {
        readings("A,urn:test:key\n");
        String mapping = SOURCE + READING + """
                ex:join rml:logicalSource [rml:source "keys.json";
                    rml:referenceFormulation <urn:example:jena:jsonld13:v1>];
                    rr:subjectMap [rml:reference "subject"];
                    rr:predicateObjectMap [rr:predicate ex:found; rr:objectMap [
                        rml:starMap [rml:quotedTriplesMap ex:reading; rml:nonAssertedTriplesMap ex:reading;
                            rr:joinCondition [rr:child "object"; rr:parent "v"]]]].
                """;
        String doc = JsonLd13Test.item("{\"@value\":\"urn:test:key\"}");
        Files.writeString(directory.resolve("keys.json"), doc);
        assertEquals(Set.of(new Quad(DEFAULT, createURI("urn:test:s"), ex("found"), reading("A", "urn:test:key"))), run(mapping));
        Files.writeString(directory.resolve("keys.json"), doc.replace("@value", "@id"));
        assertTrue(run(mapping).isEmpty());
    }

    @Test
    void differentSourcesWithEqualRenderedValuesShareTheSameTriple() throws Exception {
        readings("B,20\n");
        Files.writeString(directory.resolve("second.csv"), "id,v\nB,20\n");
        String another = (SOURCE + READING + OWNER).replace("ex:rows", "ex:second")
                .replace("ex:reading", "ex:more").replace("ex:account", "ex:another")
                .replace("readings.csv", "second.csv");
        var result = run(SOURCE + READING + OWNER + another);
        assertEquals(2, result.size());
        assertEquals(1, result.stream().map(Quad::getObject).distinct().count());
        assertEquals(2, result.stream().map(Quad::getSubject).distinct().count());
        var distinct = run(SOURCE + READING + OWNER + another.replace("meter/", "gauge/"));
        assertEquals(2, distinct.stream().map(Quad::getObject).distinct().count());
    }
}
