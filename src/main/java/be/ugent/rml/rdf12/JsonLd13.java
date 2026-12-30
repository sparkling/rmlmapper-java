package be.ugent.rml.rdf12;

import be.ugent.rml.NAMESPACES;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.irix.IRIx;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.Quad;

import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

import static be.ugent.rml.rdf12.ProfileJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.apache.jena.graph.NodeFactory.createBlankNode;
import static org.apache.jena.graph.NodeFactory.createURI;

/**
 * Experimental, explicitly selected JSON-LD dataset profile. No registry changes or context I/O.
 * Every read owns its blank nodes and stages all quads before returning.
 */
public final class JsonLd13 {
    public static final String PROFILE = "urn:example:jena:jsonld13:v1";
    private static final Pattern LABEL = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    private static final Node FIRST = createURI(NAMESPACES.RDF + "first");
    private static final Node REST = createURI(NAMESPACES.RDF + "rest");
    private static final Node NIL = createURI(NAMESPACES.RDF + "nil");
    private final Map<String, Node> blanks = new HashMap<>();
    private final Map<String, String> aliases = new HashMap<>();
    private final Map<String, byte[]> contexts = new HashMap<>();
    private final Map<String, String> digests = new HashMap<>();
    private final Set<String> active = new HashSet<>();
    private final Set<Quad> result = new LinkedHashSet<>();
    private IRIx base;
    private int rows;

    private JsonLd13() {}

    public static Set<Quad> read(InputStream input) {
        return read(input, null, Map.of(), Map.of());
    }

    public static Set<Quad> read(InputStream input, String base, Map<String, byte[]> contexts,
                                 Map<String, String> sha256) {
        if (input == null || contexts == null || sha256 == null) throw error("OPTIONS", "api#");
        var reader = new JsonLd13();
        reader.options(base, contexts, sha256);
        reader.document(object(ProfileJson.read(input), "doc#"));
        // Even a short document can expand past the output budget through aliases or lists.
        write(reader.result);
        return Collections.unmodifiableSet(reader.result);
    }

    /** A collection represents the default graph and exactly the named graphs present in its quads. */
    public static byte[] write(Collection<Quad> quads) {
        if (quads == null) throw error("OPTIONS", "api#");
        return new ExpandedJson().write(quads::iterator, null);
    }

    /** The caller supplies a stable snapshot with complete named graph inventory. */
    public static byte[] write(DatasetGraph dataset) {
        if (dataset == null) throw error("OPTIONS", "api#");
        return new ExpandedJson().write(dataset::find, dataset::listGraphNodes);
    }

    private void options(String supplied, Map<String, byte[]> map, Map<String, String> hashes) {
        limit(map.size() > 8 || hashes.size() > 8, "api#");
        for (Map.Entry<?, ?> entry : hashes.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !(entry.getValue() instanceof String digest)
                    || !digest.matches("[0-9a-f]{64}")) throw error("OPTIONS", "api#");
            digests.put(key, digest);
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !(entry.getValue() instanceof byte[] bytes)
                    || !digests.containsKey(key)) throw error("OPTIONS", "api#");
            absolute(key, "OPTIONS", "api#");
            contexts.put(key, bytes);
        }
        if (contexts.size() != digests.size()) throw error("OPTIONS", "api#");
        contexts.replaceAll((key, bytes) -> {
            limit(bytes.length > 65536 || key.getBytes(UTF_8).length > MAX_STRING, "api#");
            return bytes.clone();
        });
        if (supplied != null) base = suppliedBase(supplied);
    }

    static IRIx suppliedBase(String supplied) {
        limit(supplied.getBytes(UTF_8).length > MAX_STRING, "api#");
        return base(supplied, "api#");
    }

    private static IRIx absolute(Object value, String code, String path) {
        if (value instanceof String text) {
            try {
                return NativeTerms.iri(text, false);
            } catch (RuntimeException ex) {
                throw error(code, path);
            }
        }
        throw error(code, path);
    }

    private static IRIx base(Object value, String path) {
        IRIx iri = absolute(value, "BASE", path);
        if (!iri.str().matches("(?i)https?://(?:[^/?#@]*@)?(?:\\[[^\\]]+]|[^:/?#@]+)(?::[0-9]*)?(?:[/?][^#]*)?")) {
            throw error("BASE", path);
        }
        return iri;
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void lookup(Object reference, String path, boolean imported) {
        String key = absolute(reference, "CONTEXT", path).str();
        if (!active.add(key)) throw error("CYCLE", path);
        limit(active.size() > 4, path);
        byte[] bytes = contexts.get(key);
        if (bytes == null) throw error("OFFLINE", path);
        if (!digest(bytes).equals(digests.get(key))) throw error("DIGEST", path);
        String id = "ctx" + active.size() + "#";
        Object remote = parse(bytes, id);
        if (!(remote instanceof Map<?, ?> wrapper) || !wrapper.keySet().equals(Set.of("@context"))) {
            throw error("CONTEXT", id);
        }
        context(wrapper.get("@context"), id + "/@context", imported);
        active.remove(key);
    }

    private void context(Object value, String path, boolean imported) {
        if (value instanceof String && !imported) {
            lookup(value, path, false);
            return;
        }
        if (!(value instanceof Map<?, ?>)) throw error("CONTEXT", path);
        var fields = object(value, path);
        if (fields.containsKey("@version") && !new NumberToken("1.1").equals(fields.get("@version"))) {
            throw error("VERSION", path + "/@version");
        }
        if (fields.containsKey("@base")) {
            if (!active.isEmpty()) throw error("CONTEXT", path + "/@base");
            base = base(fields.get("@base"), path + "/@base");
        }
        if (fields.containsKey("@import")) {
            if (imported) throw error("CONTEXT", path + "/@import");
            lookup(fields.get("@import"), path + "/@import", true);
        }
        for (String key : fields.keySet()) {
            if (Set.of("@version", "@base", "@import").contains(key)) continue;
            String at = child(path, key);
            if (!LABEL.matcher(key).matches()) throw error("CONTEXT", at);
            if (aliases.containsKey(key)) throw error("COLLISION", at);
            aliases.put(key, absolute(fields.get(key), "CONTEXT", at).str());
        }
    }

    @SuppressWarnings("unchecked") // ProfileJson produces only string keys.
    private static Map<String, Object> object(Object value, String path) {
        if (!(value instanceof Map<?, ?>)) throw error("SHAPE", path);
        return (Map<String, Object>) value;
    }

    private static List<?> array(Object value, String path, boolean allowEmpty) {
        if (!(value instanceof List<?> list) || !allowEmpty && list.isEmpty()) throw error("SHAPE", path);
        return list;
    }

    private Node id(Object value, String path) {
        if (!(value instanceof String text)) throw error("POSITION", path);
        if (text.startsWith("_:")) {
            if (!LABEL.matcher(text.substring(2)).matches()) throw error("IRI", path);
            return blanks.computeIfAbsent(text, k -> createBlankNode());
        }
        IRIx ref;
        try {
            ref = NativeTerms.iri(text, true);
        } catch (RuntimeException ex) {
            throw error("IRI", path);
        }
        if (ref.isRelative()) {
            if (base == null) throw error("BASE", path);
            try {
                ref = base.resolve(ref);
            } catch (RuntimeException ex) {
                throw error("IRI", path);
            }
        }
        limit(ref.str().getBytes(UTF_8).length > MAX_STRING, path);
        return createURI(absolute(ref.str(), "IRI", path).str());
    }

    private String expand(Object value, String path) {
        if (!(value instanceof String key) || key.startsWith("_:")) throw error("POSITION", path);
        return absolute(aliases.getOrDefault(key, key), "IRI", path).str();
    }

    private void document(Map<String, Object> doc) {
        if (!PROFILE.equals(doc.get("profile"))) throw error("VERSION", "doc#/profile");
        if (!doc.containsKey("graphs") || !Set.of("@context", "profile", "graphs").containsAll(doc.keySet())) {
            throw error("SHAPE", "doc#");
        }
        if (doc.containsKey("@context")) context(doc.get("@context"), "doc#/@context", false);
        List<?> graphs = array(doc.get("graphs"), "doc#/graphs", false);
        limit(graphs.size() > MAX_GRAPHS, "doc#/graphs");
        Set<Node> seen = new HashSet<>();
        for (int i = 0; i < graphs.size(); i++) {
            String path = "doc#/graphs/" + i;
            var fields = object(graphs.get(i), path);
            if (!fields.keySet().equals(i == 0 ? Set.of("@graph") : Set.of("@graph", "@id"))) {
                throw error("SHAPE", path);
            }
            Node graph = i == 0 ? Quad.defaultGraphNodeGenerated : id(fields.get("@id"), path + "/@id");
            if (i > 0 && (Quad.isDefaultGraph(graph) || Quad.isUnionGraph(graph))) {
                throw error("POSITION", path + "/@id");
            }
            if (!seen.add(graph)) throw error("COLLISION", path + "/@id");
            var nodes = array(fields.get("@graph"), path + "/@graph", true);
            if (i > 0 && nodes.isEmpty()) throw error("EMPTY_GRAPH", path + "/@graph");
            for (int j = 0; j < nodes.size(); j++) node(graph, nodes.get(j), path + "/@graph/" + j);
        }
    }

    private void node(Node graph, Object value, String path) {
        var fields = object(value, path);
        if (fields.size() < 2 || !fields.containsKey("@id") ||
                fields.keySet().stream().anyMatch(k -> k.startsWith("@") && !k.equals("@id"))) {
            throw error("SHAPE", path);
        }
        Node subject = id(fields.get("@id"), path + "/@id");
        Set<String> seen = new HashSet<>();
        for (String key : fields.keySet()) {
            if (key.equals("@id")) continue;
            String at = child(path, key);
            String property = expand(key, at);
            if (!seen.add(property)) throw error("COLLISION", at);
            List<?> items = array(fields.get(key), at, false);
            for (int i = 0; i < items.size(); i++) {
                Node object = item(graph, items.get(i), at + "/" + i);
                result.add(new Quad(graph, subject, createURI(property), object));
            }
        }
    }

    private Node item(Node graph, Object item, String path) {
        if (!(item instanceof Map<?, ?> fields)) throw error("POSITION", path);
        if (fields.containsKey("@list")) {
            if (fields.size() != 1) throw error("SHAPE", path);
            List<?> entries = array(fields.get("@list"), path + "/@list", true);
            rows += 1 + 2 * entries.size();
            limit(rows > MAX_ROWS, path);
            Node head = entries.isEmpty() ? NIL : createBlankNode();
            Node cell = head;
            for (int i = 0; i < entries.size(); i++) {
                Node next = i + 1 == entries.size() ? NIL : createBlankNode();
                result.add(new Quad(graph, cell, FIRST, term(entries.get(i), path + "/@list/" + i, 0)));
                result.add(new Quad(graph, cell, REST, next));
                cell = next;
            }
            return head;
        }
        limit(++rows > MAX_ROWS, path);
        return term(item, path, 0);
    }

    private Node term(Object value, String path, int depth) {
        if (!(value instanceof Map<?, ?> fields) || fields.containsKey("@list")) throw error("POSITION", path);
        if (fields.containsKey("@value")) return literal(object(value, path), path);
        if (fields.size() != 1) throw error("SHAPE", path);
        if (fields.containsKey("@id")) return id(fields.get("@id"), path + "/@id");
        if (!(fields.get("triple") instanceof List<?> triple) || triple.size() != 3) throw error("SHAPE", path);
        limit(depth >= MAX_TRIPLES, path);
        return NodeFactory.createTripleTerm(id(triple.get(0), path + "/triple/0"),
                createURI(expand(triple.get(1), path + "/triple/1")), term(triple.get(2), path + "/triple/2", depth + 1));
    }

    private Node literal(Map<String, Object> fields, String path) {
        if (!Set.of("@value", "@type", "@language", "@direction").containsAll(fields.keySet())) {
            throw error("SHAPE", path);
        }
        if (!fields.values().stream().allMatch(String.class::isInstance)) throw error("LITERAL", path);
        String language = (String) fields.get("@language");
        String direction = (String) fields.get("@direction");
        if (language != null && fields.containsKey("@type") || language == null && direction != null) {
            throw error("LITERAL", path);
        }
        String datatype = fields.containsKey("@type") ? expand(fields.get("@type"), path + "/@type") : null;
        try {
            return NativeTerms.literal((String) fields.get("@value"), datatype, language, direction);
        } catch (IllegalStateException ex) {
            throw error("LOSS", path);
        } catch (RuntimeException ex) {
            throw error("LITERAL", path);
        }
    }
}
