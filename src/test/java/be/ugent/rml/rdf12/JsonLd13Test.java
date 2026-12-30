package be.ugent.rml.rdf12;

import org.apache.jena.graph.Node;
import org.apache.jena.riot.RiotException;
import org.apache.jena.sparql.core.Quad;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.apache.jena.graph.NodeFactory.*;
import static org.junit.jupiter.api.Assertions.*;

class JsonLd13Test {
    static final String PROFILE = "urn:example:jena:jsonld13:v1";
    static final String OPEN = "{\"profile\":\"" + PROFILE + "\",\"graphs\":[{\"@graph\":[";
    static final String CLOSE = "]}]}";

    static ByteArrayInputStream input(String s) {
        return new ByteArrayInputStream(s.getBytes(UTF_8));
    }

    static Set<Quad> read(String text) {
        return JsonLd13.read(input(text));
    }

    static String item(String item) {
        return OPEN + "{\"@id\":\"urn:test:s\",\"urn:test:p\":[" + item + "]}" + CLOSE;
    }

    static String triple(String inner) {
        return "{\"triple\":[\"urn:test:t\",\"urn:test:q\"," + inner + "]}";
    }

    @Test
    void exactLexicalTermsAndRecursiveBlanks() {
        String term = triple("{\"triple\":[\"_:b00000\",\"urn:test:q\","
                + "{\"@value\":\"hi\\u000a🌱\",\"@language\":\"en\",\"@direction\":\"rtl\"}]}");
        String doc = OPEN + "{\"@id\":\"_:b00000\",\"urn:test:p\":[" + term + "]}]},"
                + "{\"@id\":\"_:b00000\",\"@graph\":[{\"@id\":\"urn:test:s\","
                + "\"urn:test:p\":[{\"@id\":\"_:b00000\"}]}" + CLOSE;
        Set<Quad> rows = read(doc);
        assertEquals(2, rows.size());
        var blank = rows.stream().filter(Quad::isDefaultGraph).findFirst().orElseThrow().getSubject();
        assertTrue(blank.isBlank());
        var inner = createTripleTerm(blank, createURI("urn:test:q"), createLiteralDirLang("hi\n🌱", "en", "rtl"));
        var outer = createTripleTerm(createURI("urn:test:t"), createURI("urn:test:q"), inner);
        assertEquals(Set.of(new Quad(Quad.defaultGraphNodeGenerated, blank, createURI("urn:test:p"), outer),
                new Quad(blank, createURI("urn:test:s"), createURI("urn:test:p"), blank)), rows);
        assertEquals(doc, new String(JsonLd13.write(rows), UTF_8));
        assertNotEquals(rows, read(doc));
    }

    @Test
    void noImplicitAssertionsValueConversionOrLanguageFolding() {
        String dt = "http://www.w3.org/2001/XMLSchema#integer";
        String a = "{\"@value\":\"01\",\"@type\":\"" + dt + "\"}";
        String b = a.replace("01\"", "1\"");
        String c = a.replace("01\"", "NaN\"");
        String tag = "{\"@value\":\"x\",\"@language\":\"fr\",\"@direction\":\"ltr\"}";
        String data = String.join(",", a, b, a, c, tag, tag.replace("ltr", "rtl"), triple(a), triple(b));
        var rows = read(item(data));
        assertEquals(7, rows.size());
        assertEquals(rows, read(new String(JsonLd13.write(rows), UTF_8)));
        assertTrue(rows.stream().allMatch(q -> q.getSubject().equals(createURI("urn:test:s"))));
    }

    @Test
    void pinnedImportRelativeIdAndSharedListObjects() throws Exception {
        String key = "https://example.org/context";
        byte[] ctx = "{\"@context\":{\"edge\":\"urn:test:p\"}}".getBytes(UTF_8);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(ctx));
        String list = "{\"@list\":[{\"@id\":\"_:a\"}]}";
        String doc = item(list + "," + list).replace("urn:test:p", "edge").replace("urn:test:s", "../s")
                .replace("\"graphs\":", "\"@context\":{\"@version\":1.1,\"@import\":\"" + key + "\"},\"graphs\":");
        String base = "https://example.org/sub/";
        var rows = JsonLd13.read(input(doc), base, Map.of(key, ctx), Map.of(key, digest));
        assertEquals(6, rows.size());
        assertEquals(2, rows.stream().filter(q -> q.getSubject().equals(createURI("https://example.org/s"))).count());
        assertEquals(1, rows.stream().map(Quad::getObject).filter(Node::isBlank).filter(n ->
                rows.stream().noneMatch(q -> q.getSubject().equals(n))).distinct().count());
        assertEquals("JSONLD13-V1 DIGEST doc#/@context/@import", assertThrows(RiotException.class,
                () -> JsonLd13.read(input(doc), base, Map.of(key, ctx), Map.of(key, "0".repeat(64)))).getMessage());
        assertEquals("JSONLD13-V1 OFFLINE doc#/@context/@import",
                assertThrows(RiotException.class, () -> read(doc)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "SHAPE | {\"triple\":[]}",
            "POSITION | {\"triple\":[{},\"urn:test:p\",{}]}",
            "POSITION | {\"triple\":[\"urn:test:s\",\"_:b\",{}]}",
            "POSITION | {\"triple\":[\"urn:test:s\",\"urn:test:p\",{\"@list\":[]}]}",
            "LITERAL | {\"@value\":5}",
            "LITERAL | {\"@value\":\"5\",\"@direction\":\"rtl\"}",
            "LITERAL | {\"@value\":\"5\",\"@language\":\"not valid\"}",
            "LITERAL | {\"@value\":\"5\",\"@type\":\"http://www.w3.org/1999/02/22-rdf-syntax-ns#langString\"}",
            "IRI | {\"@id\":\"_:1\"}",
            "IRI | {\"@id\":\"urn:test:%GG\"}",
            "BASE | {\"@id\":\"relative\"}",
            "SHAPE | {\"@id\":\"urn:test:x\",\"unknown\":true}",
            "DUPLICATE | {\"@id\":\"x\",\"@\\u0069d\":\"y\"}",
            "JSON | {\"@value\":\"\\ud800\"}"
    })
    void invalidTerm(String code, String invalid) {
        assertTrue(assertThrows(RiotException.class, () -> read(item(invalid))).getMessage()
                .startsWith("JSONLD13-V1 " + code + " doc#"));
    }

    @Test
    void variantsAreUniqueButPrivateSubtagsMayRepeat() {
        for (String tag : List.of("sl-rozaj-rozaj", "de-1901-abcde-1901", "en-a-foo-a-bar",
                "en-9-abc-9-def", "en-9", "en-0-a", "en-abc-def-ghi-jkl", "en-US-abcd")) {
            String bad = item("{\"@value\":\"sample\",\"@language\":\"" + tag + "\"}");
            assertThrows(RiotException.class, () -> read(bad));
        }
        for (String tag : List.of("de-1901", "en-x-abc-abc", "en-9-abc", "en-0-abc-9-def")) {
            String ok = item("{\"@value\":\"sample\",\"@language\":\"" + tag + "\"}");
            var node = read(ok).iterator().next().getObject();
            assertEquals(tag, node.getLiteralLanguage());
        }
    }

    @Test
    void graphInventoryAndSyntax() {
        String empty = OPEN + CLOSE;
        String named = empty.replace("}]}", "},{\"@id\":\"urn:test:g\",\"@graph\":[]}]}");
        assertEquals(Set.of(), read(empty));
        assertEquals("JSONLD13-V1 EMPTY_GRAPH doc#/graphs/1/@graph", failure(named));
        assertEquals("JSONLD13-V1 POSITION doc#/graphs/1/@id", failure(named.replace("urn:test:g", "urn:x-arq:UnionGraph")));
        assertEquals("JSONLD13-V1 VERSION doc#/profile", failure(empty.replace(":v1", ":other")));
        assertEquals("JSONLD13-V1 JSON doc#", failure(empty + " {}"));
        assertEquals("JSONLD13-V1 ENCODING doc#", failure("\ufeff" + empty));
        assertEquals("JSONLD13-V1 ENCODING doc#", assertThrows(RiotException.class, () ->
                JsonLd13.read(new ByteArrayInputStream(new byte[]{(byte) 0xff}))).getMessage());
        assertEquals("JSONLD13-V1 COLLISION doc#/graphs/0/@graph/0/urn:test:p",
                failure(item("{\"@value\":\"x\"}").replace("\"graphs\":", "\"@context\":{\"a\":\"urn:test:p\"},\"graphs\":")
                        .replace("\"@id\":", "\"a\":[{\"@value\":\"x\"}],\"@id\":")));
    }

    private static String failure(String s) {
        return assertThrows(RiotException.class, () -> read(s)).getMessage();
    }

    @Test
    void inclusiveBoundsAndDuplicateRows() {
        String text = "{\"@value\":\"x\"}";
        String deep = text;
        for (int i = 0; i < 8; i++) deep = triple(deep);
        assertEquals(1, read(item(deep)).size());
        assertTrue(failure(item(triple(deep))).startsWith("JSONLD13-V1 LIMIT"));
        assertEquals(1, read(item(text.replace("x", "é".repeat(4096)))).size());
        assertEquals("JSONLD13-V1 LIMIT doc#", failure(item(text.replace("x", "é".repeat(4097)))));
        String many = (text + ",").repeat(4095) + text;
        assertEquals(1, read(item(many)).size());
        assertTrue(failure(item(many + "," + text)).startsWith("JSONLD13-V1 LIMIT"));
        String max = OPEN + CLOSE + " ".repeat(1_048_576 - OPEN.length() - CLOSE.length());
        assertEquals(Set.of(), read(max));
        assertEquals("JSONLD13-V1 LIMIT doc#", failure(max + " "));
    }

    @Test
    void invalidDatasetIsRejected() {
        var uri = createURI("urn:test:z");
        var term = createTripleTerm(uri, uri, uri);
        assertEquals("JSONLD13-V1 DATASET dataset#", assertThrows(RiotException.class, () ->
                JsonLd13.write(List.of(new Quad(Quad.defaultGraphNodeGenerated, term, uri, uri)))).getMessage());
    }
}
