package be.ugent.rml.rdf12;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.sparql.core.Quad;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Stable names for default reifiers. Propositions themselves are always native triple terms. */
final class Reifiers {
    private final Map<Node, String> sourceBlanks = new HashMap<>();

    // Blank node ids from the reader are fresh per read. Give them stable, source-local ordinals
    // in encounter order before evaluating joins or traversing triples maps.
    void remember(String source, Iterable<Quad> rows) {
        Map<Node, Integer> local = new HashMap<>();
        for (Quad q : rows) {
            remember(source, local, q.getGraph());
            remember(source, local, q.getSubject());
            remember(source, local, q.getObject());
        }
    }

    private void remember(String source, Map<Node, Integer> local, Node n) {
        if (n.isBlank()) {
            int ordinal = local.computeIfAbsent(n, key -> local.size());
            sourceBlanks.put(n, ordinal + ":" + source);
        } else if (n.isTripleTerm()) {
            remember(source, local, n.getTriple().getSubject());
            remember(source, local, n.getTriple().getObject());
        }
    }

    Node defaultReifier(String declaration, Node proposition) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            field(digest, declaration);
            term(digest, proposition);
            return NodeFactory.createURI("urn:rml:reifier:sha256:" + HexFormat.of().formatHex(digest.digest()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void term(MessageDigest digest, Node node) {
        if (node.isTripleTerm()) {
            digest.update((byte) 'T');
            var t = node.getTriple();
            term(digest, t.getSubject());
            term(digest, t.getPredicate());
            term(digest, t.getObject());
        } else if (node.isLiteral()) {
            digest.update((byte) 'L');
            field(digest, node.getLiteralLexicalForm());
            field(digest, node.getLiteralDatatypeURI());
            field(digest, node.getLiteralLanguage().toLowerCase(java.util.Locale.ROOT));
            field(digest, node.getLiteralBaseDirection() == null ? "" : NativeTerms.direction(node));
        } else if (node.isURI()) {
            digest.update((byte) 'I');
            field(digest, node.getURI());
        } else {
            String local = sourceBlanks.get(node);
            digest.update((byte) (local == null ? 'B' : 'D'));
            field(digest, local == null ? node.getBlankNodeLabel() : local);
        }
    }

    private static void field(MessageDigest digest, String text) {
        byte[] bytes = text.getBytes(UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
    }
}
