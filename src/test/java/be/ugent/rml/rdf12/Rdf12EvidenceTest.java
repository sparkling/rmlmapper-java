package be.ugent.rml.rdf12;

import be.ugent.rml.cli.Main;
import org.apache.jena.graph.Node;
import org.apache.jena.sparql.core.Quad;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import static org.apache.jena.graph.NodeFactory.*;
import static org.junit.jupiter.api.Assertions.*;

class Rdf12EvidenceTest {
    @TempDir Path dir;
    private static final String MAPPING = """
            @prefix r: <http://w3id.org/rml/> .
            @prefix ex: <https://example.org/> .
            ex:readings r:source "records.csv"; r:referenceFormulation r:CSV.
            ex:fact r:logicalSource ex:readings;
                r:subjectMap [r:constant ex:meter; r:graph ex:observations];
                r:predicateObjectMap [r:predicate ex:state;
                    r:objectMap [r:reference "state"; r:language "en-US"; r:direction "ltr"]].
            ex:source r:logicalSource ex:readings;
                r:subjectMap [r:graph ex:reviews; r:starMap [r:quotedTriplesMap ex:fact;
                    r:reifierMap [r:template "https://example.org/review/{serial}"]]];
                r:predicateObjectMap [r:predicate ex:status; r:objectMap [r:reference "status"]].
            """;
    private static final String ROWS = "serial,state,status\nm3,Ready,confirmed\na7,Ready,disputed\n";
    private static final Node REIFIES = createURI("http://www.w3.org/1999/02/22-rdf-syntax-ns#reifies");
    private static final Node READY = createLiteralDirLang("Ready", "en-US", "ltr");
    private static final Node TERM = createTripleTerm(ex("meter"), ex("state"), READY);

    private static Node ex(String local) {
        return createURI("https://example.org/" + local);
    }

    private static Set<Quad> evidence() {
        return Set.of(new Quad(ex("reviews"), ex("review/m3"), REIFIES, TERM),
                new Quad(ex("reviews"), ex("review/m3"), ex("status"), createLiteralString("confirmed")),
                new Quad(ex("reviews"), ex("review/a7"), REIFIES, TERM),
                new Quad(ex("reviews"), ex("review/a7"), ex("status"), createLiteralString("disputed")));
    }

    private Set<Quad> map(String mapping, String data) throws Exception {
        Files.writeString(dir.resolve("records.csv"), data);
        Files.writeString(dir.resolve("rules.ttl"), mapping);
        Main.run(new String[]{"--rdf12", "-m", "rules.ttl", "-s", "jsonld13", "-o", "out.json"}, dir.toString());
        try (var input = Files.newInputStream(dir.resolve("out.json"))) {
            return Set.copyOf(JsonLd13.read(input));
        }
    }

    @Test
    void disagreementDoesNotAssertOrMixReviews() throws Exception {
        assertEquals(evidence(), map(MAPPING, ROWS));
        assertEquals(evidence(), map(MAPPING, "serial,state,status\na7,Ready,disputed\nm3,Ready,confirmed\n"));
        assertEquals(evidence(), map(MAPPING + "ex:fact a r:NonAssertedTriplesMap.", ROWS));
    }

    @Test
    void explicitAssertionUsesOnlyTheFactGraph() throws Exception {
        var expected = new HashSet<>(evidence());
        expected.add(new Quad(ex("observations"), TERM.getTriple()));
        assertEquals(expected, map(MAPPING + "ex:fact a r:AssertedTriplesMap.", ROWS));
        assertEquals(expected, map(MAPPING.replace("r:quotedTriplesMap ex:fact;",
                "r:quotedTriplesMap ex:fact; r:assertedTriplesMap ex:fact;"), ROWS));
    }

    @ParameterizedTest
    @ValueSource(strings = {"assertedTriplesMap", "nonAssertedTriplesMap"})
    void contradictoryRequestsLeaveOutputAlone(String marker) throws Exception {
        String type = marker.equals("assertedTriplesMap") ? "NonAssertedTriplesMap" : "AssertedTriplesMap";
        String mapping = MAPPING.replace("r:quotedTriplesMap ex:fact;",
                "r:quotedTriplesMap ex:fact; r:" + marker + " ex:fact;") + "ex:fact a r:" + type + ".";
        var file = Files.writeString(dir.resolve("out.json"), "previous");
        assertThrows(IllegalArgumentException.class, () -> map(mapping, ROWS));
        assertEquals("previous", Files.readString(file));
    }

    @Test
    void onlyLanguageTagsIgnoreAsciiCase() throws Exception {
        String implicit = MAPPING.replace(";\n        r:reifierMap [r:template \"https://example.org/review/{serial}\"]", "");
        String data = "serial,state,status\nm3,Ready,confirmed\n";
        var original = map(implicit, data);
        Node owner = original.stream().filter(q -> q.getPredicate().equals(REIFIES)).findFirst().orElseThrow().getSubject();
        assertTrue(owner.getURI().startsWith("urn:rml:reifier:"));
        assertEquals(original, map(implicit.replace("en-US", "EN-us"), data));
        assertEquals(original, map(implicit.replace("en-US", "En-uS"), data));
        for (var rows : java.util.List.of(map(implicit.replace("ltr", "rtl"), data),
                map(implicit.replace("ex:meter", "ex:Meter"), data),
                map(implicit, data.replace("Ready", "ready")))) {
            assertTrue(rows.stream().noneMatch(q -> q.getSubject().equals(owner)));
        }
    }

    @Test
    void oneReportCanReifyMultipleStatements() throws Exception {
        String mapping = MAPPING + """
                ex:location r:logicalSource ex:readings;
                    r:subjectMap [r:constant ex:meter; r:graph ex:inventory];
                    r:predicateObjectMap [r:predicate ex:room; r:object ex:lab].
                ex:detail r:logicalSource ex:readings;
                    r:subjectMap [r:graph ex:reviews; r:starMap [r:quotedTriplesMap ex:location;
                        r:reifierMap [r:constant ex:installation]]].
                ex:condition r:logicalSource ex:readings;
                    r:subjectMap [r:graph ex:reviews; r:starMap [r:quotedTriplesMap ex:fact;
                        r:reifierMap [r:constant ex:installation]]].
                """;
        Node location = createTripleTerm(ex("meter"), ex("room"), ex("lab"));
        var expected = new HashSet<>(evidence());
        expected.add(new Quad(ex("reviews"), ex("installation"), REIFIES, location));
        expected.add(new Quad(ex("reviews"), ex("installation"), REIFIES, TERM));
        assertEquals(expected, map(mapping, ROWS));
        expected.add(new Quad(ex("inventory"), location.getTriple()));
        assertEquals(expected, map(mapping + "ex:location a r:AssertedTriplesMap. ex:fact a r:NonAssertedTriplesMap.", ROWS));
    }

    @Test
    void numericExtensionRetainsLanguageAndDirection() throws Exception {
        var data = map(MAPPING.replace("en-US", "EN-9-ABC"), ROWS);
        var expected = createLiteralDirLang("Ready", "en-9-abc", "ltr");
        var terms = data.stream().filter(q -> q.getPredicate().equals(REIFIES)).map(Quad::getObject).toList();
        assertEquals(2, terms.size());
        for (Node term : terms) assertEquals(expected, term.getTriple().getObject());
    }
}
