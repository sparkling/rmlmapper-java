package be.ugent.rml.rdf12;

import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.graph.Node;
import org.apache.jena.riot.RiotException;
import org.apache.jena.sparql.core.Quad;

import java.util.*;
import java.util.function.Supplier;

import static be.ugent.rml.rdf12.ProfileJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Expanded dataset rendering. A single blank label map spans every graph and nested triple. */
final class ExpandedJson {
    private static final String DATASET = "dataset#";
    private final Map<Node, Set<Quad>> graphs = new LinkedHashMap<>();
    private final Map<Node, String> labels = new HashMap<>();
    private final StringBuilder out = new StringBuilder();
    private boolean invalid;

    // A source may itself throw RiotException. Wrap only calls into the source so that
    // validation errors such as LIMIT keep their own diagnostics.
    private record Cursor<T>(Iterator<T> iterator) implements AutoCloseable {
        Cursor(Supplier<Iterator<T>> open) {
            this(access(() -> Objects.requireNonNull(open.get())));
        }

        private static <V> V access(Supplier<V> operation) {
            try {
                return operation.get();
            } catch (RuntimeException ex) {
                throw new RiotException("JSONLD13-V1 IO dataset#", ex);
            }
        }

        boolean hasNext() { return access(iterator::hasNext); }
        T next() { return access(iterator::next); }

        @Override public void close() {
            access(() -> {
                Iter.close(iterator);
                return null;
            });
        }
    }

    byte[] write(Supplier<Iterator<Quad>> source, Supplier<Iterator<Node>> graphNames) {
        graphs.put(Quad.defaultGraphNodeGenerated, new LinkedHashSet<>());
        Set<Node> names = new HashSet<>();
        int count = 0;
        int listed = 1;
        try (var inventory = graphNames == null ? null : new Cursor<>(graphNames);
             var rows = new Cursor<>(source)) {
            while (inventory != null && inventory.hasNext()) {
                limit(++listed > MAX_GRAPHS, DATASET);
                Node name = inventory.next();
                if (resource(name) && !Quad.isDefaultGraph(name) && !Quad.isUnionGraph(name)) names.add(name);
                else invalid = true;
            }
            while (rows.hasNext()) {
                limit(++count > MAX_ROWS, DATASET);
                Quad row = rows.next();
                if (row == null) {
                    invalid = true;
                    continue;
                }
                Node graph = row.getGraph();
                invalid |= !resource(graph) || Quad.isUnionGraph(graph);
                invalid |= !resource(row.getSubject());
                invalid |= !iri(row.getPredicate());
                checkObject(row.getObject(), 0);
                if (graph != null) {
                    if (Quad.isDefaultGraph(graph)) {
                        graph = Quad.defaultGraphNodeGenerated;
                        row = new Quad(graph, row.asTriple());
                    }
                    graphs.computeIfAbsent(graph, k -> new LinkedHashSet<>()).add(row);
                    if (inventory == null) limit(graphs.size() > MAX_GRAPHS, DATASET);
                }
            }
        }
        if (invalid) throw error("DATASET", DATASET);
        if (graphNames != null) {
            if (names.size() + 1 != listed || graphs.keySet().stream().anyMatch(
                    n -> !Quad.isDefaultGraph(n) && !names.contains(n))) throw error("INVENTORY", DATASET);
            if (graphs.size() != listed) throw error("EMPTY_GRAPH", DATASET);
        }
        return render();
    }

    private static void size(String s) {
        limit(s != null && (s.length() > MAX_STRING || s.getBytes(UTF_8).length > MAX_STRING), DATASET);
    }

    private static boolean iri(Node n) {
        if (n == null || !n.isURI()) return false;
        size(n.getURI());
        return NativeTerms.absolute(n.getURI());
    }

    private static boolean resource(Node n) {
        return n != null && (n.isBlank() || iri(n));
    }

    private void checkObject(Node n, int depth) {
        if (n != null && n.isTripleTerm()) {
            limit(depth >= MAX_TRIPLES, DATASET);
            var t = n.getTriple();
            invalid |= !resource(t.getSubject());
            invalid |= !iri(t.getPredicate());
            checkObject(t.getObject(), depth + 1);
        } else if (n != null && n.isLiteral()) {
            size(n.getLiteralLexicalForm());
            size(n.getLiteralLanguage());
            size(n.getLiteralDatatypeURI());
            invalid |= !NativeTerms.validLiteral(n);
        } else invalid |= !resource(n);
    }

    private byte[] render() {
        out.append("{\"profile\":\"").append(JsonLd13.PROFILE).append("\",\"graphs\":[");
        for (var entry : graphs.entrySet()) {
            if (Quad.isDefaultGraph(entry.getKey())) {
                out.append('{');
            } else {
                out.append(",{\"@id\":");
                id(entry.getKey());
                out.append(',');
            }
            out.append("\"@graph\":[");
            boolean first = true;
            for (Quad row : entry.getValue()) {
                if (!first) out.append(',');
                first = false;
                out.append("{\"@id\":");
                id(row.getSubject());
                out.append(',');
                string(row.getPredicate().getURI());
                out.append(":[");
                term(row.getObject());
                out.append("]}");
                limit(out.length() > MAX_BYTES, "output#");
            }
            out.append("]}");
        }
        byte[] bytes = out.append("]}").toString().getBytes(UTF_8);
        limit(bytes.length > MAX_BYTES, "output#");
        // Apply the same event and container bounds to the fully expanded form.
        parse(bytes, "output#");
        return bytes;
    }

    private void id(Node n) {
        string(n.isBlank() ? labels.computeIfAbsent(n, k -> String.format(Locale.ROOT, "_:b%05d", labels.size())) : n.getURI());
    }

    private void term(Node n) {
        if (n.isTripleTerm()) {
            var t = n.getTriple();
            out.append("{\"triple\":[");
            id(t.getSubject());
            out.append(',');
            string(t.getPredicate().getURI());
            out.append(',');
            term(t.getObject());
            out.append(']');
        } else if (n.isLiteral()) {
            out.append("{\"@value\":");
            string(n.getLiteralLexicalForm());
            if (n.getLiteralLanguage().isEmpty()) {
                out.append(",\"@type\":");
                string(n.getLiteralDatatypeURI());
            } else {
                out.append(",\"@language\":");
                string(n.getLiteralLanguage());
                if (NativeTerms.direction(n) != null) {
                    out.append(",\"@direction\":");
                    string(NativeTerms.direction(n));
                }
            }
        } else {
            out.append("{\"@id\":");
            id(n);
        }
        out.append('}');
    }

    private void string(String s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 32) out.append("\\u00").append(HexFormat.of().toHexDigits((byte) c));
            else {
                if (c == '"' || c == '\\') out.append('\\');
                out.append(c);
            }
        }
        out.append('"');
    }
}
