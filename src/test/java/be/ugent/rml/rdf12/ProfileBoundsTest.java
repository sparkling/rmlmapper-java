package be.ugent.rml.rdf12;

import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.graph.Node;
import org.apache.jena.riot.RiotException;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.DatasetGraphWrapper;
import org.apache.jena.sparql.core.Quad;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.*;

import static be.ugent.rml.rdf12.JsonLd13Test.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.apache.jena.graph.NodeFactory.createURI;
import static org.junit.jupiter.api.Assertions.*;

class ProfileBoundsTest {
    private static void fails(String message, org.junit.jupiter.api.function.Executable action) {
        assertEquals("JSONLD13-V1 " + message, assertThrows(RiotException.class, action).getMessage());
    }

    @Test
    void namedGraphInventoryIsCheckedBeforeOutput() {
        Node n = createURI("urn:test:n");
        var q = new Quad(n, n, n, n);
        class Inventory extends DatasetGraphWrapper {
            List<Node> names = List.of(n);
            List<Quad> rows = List.of(q);

            Inventory() { super(DatasetGraphFactory.create()); }
            @Override public Iterator<Node> listGraphNodes() { return names.iterator(); }
            @Override public Iterator<Quad> find() { return rows.iterator(); }
        }
        var dataset = new Inventory();
        assertEquals(Set.of(q), read(new String(JsonLd13.write(dataset), UTF_8)));
        dataset.names = List.of();
        fails("INVENTORY dataset#", () -> JsonLd13.write(dataset));
        dataset.names = List.of(n, n);
        fails("INVENTORY dataset#", () -> JsonLd13.write(dataset));
        dataset.names = List.of(n);
        dataset.rows = List.of();
        fails("EMPTY_GRAPH dataset#", () -> JsonLd13.write(dataset));
        dataset.rows = Collections.nCopies(4097, q);
        fails("LIMIT dataset#", () -> JsonLd13.write(dataset));
    }

    @Test
    void graphLimitCountsDefaultAndRowsCountBeforeDeduplication() {
        Node s = createURI("urn:test:s");
        List<Quad> rows = new ArrayList<>();
        for (int i = 0; i < 127; i++) rows.add(new Quad(createURI("urn:test:g" + i), s, s, s));
        String encoded = new String(JsonLd13.write(rows), UTF_8);
        assertEquals(new HashSet<>(rows), read(encoded));
        rows.add(new Quad(createURI("urn:test:more"), s, s, s));
        fails("LIMIT dataset#", () -> JsonLd13.write(rows));
        fails("LIMIT doc#/graphs", () -> read(encoded.substring(0, encoded.length() - 2) + ",{}]}"));
        assertEquals(Set.of(rows.getFirst()), read(new String(JsonLd13.write(Collections.nCopies(4096, rows.getFirst())), UTF_8)));
        fails("LIMIT dataset#", () -> JsonLd13.write(Collections.nCopies(4097, rows.getFirst())));
    }

    @Test
    void oversizedExpandedTextOrEventCountIsRefusedOnRead() {
        String alias = "urn:test:" + "a".repeat(8000);
        String many = String.join(",", java.util.stream.IntStream.range(0, 136)
                .mapToObj(i -> "{\"@value\":\"" + i + "\"}").toList());
        String text = item(many).replace("\"graphs\":", "\"@context\":{\"p\":\"" + alias + "\"},\"graphs\":")
                .replace("\"urn:test:p\"", "\"p\"");
        fails("LIMIT output#", () -> read(text));
        String triples = String.join(",", java.util.stream.IntStream.range(0, 4096)
                .mapToObj(i -> triple(triple("{\"@value\":\"" + i + "\"}"))).toList());
        fails("LIMIT output#", () -> read(item(triples)));
    }

    @Test
    void rawEventsAndContainersHaveIndependentInclusiveBounds() {
        String events = "[" + "0,".repeat(65534) + "0]";
        fails("SHAPE doc#", () -> read(events));
        fails("LIMIT doc#", () -> read(events.replace("]", ",0]")));
        String containers = "[".repeat(64) + "]".repeat(64);
        fails("SHAPE doc#", () -> read(containers));
        fails("LIMIT doc#", () -> read("[" + containers + "]"));
    }

    @Test
    void offlineChainCycleAndBounds() throws Exception {
        String doc = (OPEN + CLOSE).replace("\"graphs\"", "\"@context\":\"urn:test:0\",\"graphs\"");
        Map<String, byte[]> contexts = new HashMap<>();
        Map<String, String> pins = new HashMap<>();
        for (int i = 0; i < 4; i++) {
            String ref = i == 3 ? "{}" : "\"urn:test:" + (i + 1) + "\"";
            pin(contexts, pins, i, "{\"@context\":" + ref + "}");
        }
        assertEquals(Set.of(), JsonLd13.read(input(doc), null, contexts, pins));
        pin(contexts, pins, 3, "{\"@context\":\"urn:test:0\"}");
        fails("CYCLE ctx4#/@context", () -> JsonLd13.read(input(doc), null, contexts, pins));
        pin(contexts, pins, 3, "{\"@context\":\"urn:test:4\"}");
        fails("LIMIT ctx4#/@context", () -> JsonLd13.read(input(doc), null, contexts, pins));
        pin(contexts, pins, 0, "{\"@context\":{}}" + " ".repeat(65521));
        assertEquals(Set.of(), JsonLd13.read(input(doc), null, contexts, pins));
        for (int i = 4; i < 8; i++) pin(contexts, pins, i, "{}");
        assertEquals(Set.of(), JsonLd13.read(input(doc), null, contexts, pins));
        pin(contexts, pins, 7, " ".repeat(65537));
        fails("LIMIT api#", () -> JsonLd13.read(input(doc), null, contexts, pins));
        pin(contexts, pins, 7, "{}");
        pin(contexts, pins, 8, "{}");
        fails("LIMIT api#", () -> JsonLd13.read(input(doc), null, contexts, pins));
    }

    private static void pin(Map<String, byte[]> contexts, Map<String, String> pins, int i, String value) throws Exception {
        byte[] bytes = value.getBytes(UTF_8);
        contexts.put("urn:test:" + i, bytes);
        pins.put("urn:test:" + i, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    }

    @Test
    void aliasesResolveExactlyWithoutNamespaceOrIdExpansion() {
        String text = item("{\"@id\":\"rel\"}").replace("\"graphs\":",
                "\"@context\":{\"@base\":\"https://example.org/\",\"@version\":1.1,\"rel\":\"urn:test:alias\"},\"graphs\":");
        assertEquals(createURI("https://example.org/rel"), read(text).iterator().next().getObject());
        fails("VERSION doc#/@context/@version", () -> read(text.replace("1.1,", "1.10,")));
        fails("BASE api#", () -> JsonLd13.read(input(text), "urn:test:base", Map.of(), Map.of()));
        fails("BASE doc#/@context/@base", () -> read(text.replace("https://example.org/", "https://example.org/#x")));
        fails("BASE doc#/@context/@base", () -> read(text.replace("https://example.org/", "https:///x")));
    }

    @Test
    void inventoryFailureIsReportedWithCause() {
        var problem = new IllegalStateException();
        var dataset = new DatasetGraphWrapper(DatasetGraphFactory.create()) {
            @Override public Iterator<Node> listGraphNodes() { throw problem; }
        };
        var error = assertThrows(RiotException.class, () -> JsonLd13.write(dataset));
        assertEquals("JSONLD13-V1 IO dataset#", error.getMessage());
        assertSame(problem, error.getCause());
    }

    @Test
    void iteratorFailuresNeverImpersonateProfileErrors() {
        var cause = new RiotException("source failure");
        for (boolean failOnNext : List.of(true, false)) {
            class Broken<T> implements Iterator<T> {
                @Override public boolean hasNext() {
                    if (failOnNext) return true;
                    throw cause;
                }
                @Override public T next() { throw cause; }
            }
            for (boolean inventory : List.of(true, false)) {
                var dataset = new DatasetGraphWrapper(DatasetGraphFactory.create()) {
                    @Override public Iterator<Node> listGraphNodes() {
                        return inventory ? new Broken<>() : Collections.emptyIterator();
                    }
                    @Override public Iterator<Quad> find() {
                        return inventory ? Collections.emptyIterator() : new Broken<>();
                    }
                };
                var error = assertThrows(RiotException.class, () -> JsonLd13.write(dataset));
                assertEquals("JSONLD13-V1 IO dataset#", error.getMessage());
                assertSame(cause, error.getCause());
            }
            var collection = new ArrayList<Quad>() {
                @Override public Iterator<Quad> iterator() { return new Broken<>(); }
            };
            var error = assertThrows(RiotException.class, () -> JsonLd13.write(collection));
            assertEquals("JSONLD13-V1 IO dataset#", error.getMessage());
            assertSame(cause, error.getCause());
        }
    }

    @Test
    void openingAndClosingIteratorsPreserveTheFirstFailure() {
        var open = new RiotException("open failed");
        var close = new RiotException("close failed");
        var dataset = new DatasetGraphWrapper(DatasetGraphFactory.create()) {
            @Override public Iterator<Node> listGraphNodes() {
                return Iter.onClose(Collections.emptyIterator(), () -> { throw close; });
            }
            @Override public Iterator<Quad> find() { throw open; }
        };
        var error = assertThrows(RiotException.class, () -> JsonLd13.write(dataset));
        assertEquals("JSONLD13-V1 IO dataset#", error.getMessage());
        assertSame(open, error.getCause());
        assertEquals(1, error.getSuppressed().length);
        assertSame(close, error.getSuppressed()[0].getCause());
    }

    @Test
    void runtimeInputFailuresKeepTheirCause() {
        var cause = new RiotException("stream failure");
        var source = new InputStream() {
            @Override public int read() { throw cause; }
        };
        var error = assertThrows(RiotException.class, () -> JsonLd13.read(source));
        assertEquals("JSONLD13-V1 IO doc#", error.getMessage());
        assertSame(cause, error.getCause());
    }

    @Test
    void inputFailureLeavesStreamOpenAndPreservesCause() {
        var problem = new IOException();
        var source = new InputStream() {
            @Override public int read() throws IOException { throw problem; }
            @Override public void close() { fail("caller owns input"); }
        };
        var error = assertThrows(RiotException.class, () -> JsonLd13.read(source));
        assertEquals("JSONLD13-V1 IO doc#", error.getMessage());
        assertSame(problem, error.getCause());
    }

    @Test
    void aValidFieldNameIsCheckedBeforeTheFollowingColonOrValue() {
        String longKey = "a".repeat(8193);
        for (String suffix : List.of("", "}", ":}", ":?", ":1e}", ":false}", ":[]}", " garbage")) {
            fails("DUPLICATE doc#", () -> read("{\"x\":1,\"\\u0078\"" + suffix));
            fails("LIMIT doc#", () -> read("{\"" + longKey + "\"" + suffix));
        }
        fails("JSON doc#", () -> read("{\"x\":1,\"x"));
        fails("JSON doc#", () -> read("{\"x\":1,\"x\\ud800\":0}"));
        fails("DUPLICATE doc#", () -> read("{\"🚦\":0,\"\\ud83d\\udea6\":}"));
        fails("DUPLICATE doc#", () -> read("{\"🚦\":0,\"\\ud83d\\udea6\":1}"));
    }

    @Test
    void finalTokenAndTrailingWhitespace() {
        for (String value : List.of("true", "false", "null", "-3", "1.5e+2", "\"abc\"", "[]")) {
            fails("SHAPE doc#", () -> read(value));
            fails("SHAPE doc#", () -> read(value + " \t\n"));
        }
        for (String text : List.of(" ", "tru", "[1", "{\"foo\":", "1e", "0.", "1e+", "1e-", "-1.", "[] 0", "[] [", "[] \"")) {
            fails("JSON doc#", () -> read(text));
        }
    }
}
