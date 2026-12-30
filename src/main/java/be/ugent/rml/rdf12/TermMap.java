package be.ugent.rml.rdf12;

import be.ugent.idlab.knows.dataio.record.Record;
import be.ugent.rml.NAMESPACES;
import be.ugent.rml.Utils;
import be.ugent.rml.extractor.Extractor;
import be.ugent.rml.extractor.ReferenceExtractor;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.irix.IRIx;
import org.apache.jena.sparql.core.Quad;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Value;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static be.ugent.rml.rdf12.NativeMapping.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** A fully validated ordinary RML term map. Native references never pass through toString(). */
final class TermMap implements Expression {
    enum Role {
        SUBJECT("SubjectMap"), REIFIER("ReifierMap"), PREDICATE("PredicateMap"), OBJECT("ObjectMap"), GRAPH("GraphMap");

        final String mapType;

        Role(String mapType) { this.mapType = mapType; }
    }
    enum Kind { IRI, BlankNode, Literal }

    private static final HexFormat ESCAPES = HexFormat.of().withUpperCase().withPrefix("%");
    private final Role role;
    private final Node constant;
    private final Kind kind;
    private final Kind declared;
    private final String datatype;
    private final String language;
    private final String direction;
    private final ReferenceExtractor reference;
    private final List<Extractor> template;

    static TermMap constant(Role role, Value value) {
        return new TermMap(role, new Fields().add("constant", value), null);
    }

    TermMap(Role role, Fields fields, Source source) {
        this.role = role;
        boolean dataset = source != null && source.dataset();
        boolean stripQuotes = source == null || !source.usesFields();
        Value fixed = fields.optional("constant");
        String ref = fields.text("reference");
        String pattern = fields.text("template");
        require((fixed == null ? 0 : 1) + (ref == null ? 0 : 1) + (pattern == null ? 0 : 1) == 1,
                "Expected one constant, reference or template for " + role);
        String type = fields.vocabulary("termType");
        datatype = fields.iri("datatype");
        language = NativeTerms.mappingLanguage(fields.text("language"));
        direction = fields.text("direction");
        boolean decorated = language != null || datatype != null || direction != null;
        declared = type == null ? null : Kind.valueOf(type);
        if (fixed != null) {
            require(!decorated, "Constant already specifies its literal fields");
            constant = checked(fromValue(fixed));
            kind = constant.isURI() ? Kind.IRI : Kind.Literal;
            require(declared == null || declared == kind, "Constant conflicts with termType");
        } else {
            constant = null;
            kind = declared != null ? declared : (decorated || role == Role.OBJECT && ref != null)
                    ? Kind.Literal : Kind.IRI;
            require(!decorated || kind == Kind.Literal, "Literal fields require a literal");
            require(role == Role.OBJECT || kind != Kind.Literal, "Literal in " + role);
            require(role != Role.PREDICATE || kind == Kind.IRI, "Predicate must be an IRI");
            if (decorated) NativeTerms.literal("", datatype, language, direction);
        }
        if (dataset && ref != null) {
            require(QuadRecord.FIELDS.contains(ref), "Unknown dataset reference: " + ref);
            require(type == null && !decorated, "Native references preserve their RDF type");
            require(!ref.equals("graph") || role == Role.GRAPH, "graph reference requires graphMap");
        }
        reference = ref == null ? null : new ReferenceExtractor(ref, stripQuotes, true);
        template = pattern == null ? null : template(pattern, dataset, stripQuotes);
    }

    void collectReferences(Set<String> names) {
        if (reference != null) names.add(reference.reference);
        if (template != null) {
            for (Extractor part : template) {
                if (part instanceof ReferenceExtractor ref) names.add(ref.reference);
            }
        }
    }

    private static List<Extractor> template(String text, boolean dataset, boolean stripQuotes) {
        boolean variable = false;
        for (int i = 0; i < text.length(); i++) {
            switch (text.charAt(i)) {
                case '\\' -> require(++i < text.length() && "\\{}".indexOf(text.charAt(i)) >= 0, "Bad template escape");
                case '{' -> {
                    require(!variable && i + 1 < text.length() && text.charAt(i + 1) != '}', "Bad template variable");
                    variable = true;
                }
                case '}' -> {
                    require(variable, "Unmatched template brace");
                    variable = false;
                }
            }
        }
        require(!variable, "Unterminated template");
        List<Extractor> parts = Utils.parseTemplate(text, stripQuotes, true);
        if (dataset) {
            for (Extractor part : parts) {
                if (part instanceof ReferenceExtractor ref) {
                    require(QuadRecord.FIELDS.contains(ref.reference), "Unknown dataset reference: " + ref.reference);
                }
            }
        }
        return parts;
    }

    private Node fromValue(Value value) {
        if (value instanceof IRI iri) {
            if (role == Role.GRAPH && Set.of(NAMESPACES.RML2, NAMESPACES.RR).contains(iri.getNamespace())
                    && iri.getLocalName().equals("defaultGraph")) return Quad.defaultGraphNodeGenerated;
            Node result = NativeTerms.uri(iri.stringValue());
            require(role != Role.GRAPH || !Quad.isDefaultGraph(result), "Reserved graph name");
            return result;
        }
        if (value instanceof Literal literal) {
            String tag = NativeTerms.mappingLanguage(literal.getLanguage().orElse(null));
            return NativeTerms.literal(literal.getLabel(), tag == null ? literal.getDatatype().stringValue() : null, tag, null);
        }
        throw new IllegalArgumentException("Constant must be an IRI or literal");
    }

    private Node checked(Node value) {
        boolean valid = switch (role) {
            case PREDICATE -> value.isURI();
            case GRAPH -> (value.isURI() || value.isBlank()) && !Quad.isUnionGraph(value);
            case SUBJECT, REIFIER -> value.isURI() || value.isBlank();
            case OBJECT -> value.isURI() || value.isBlank() || value.isLiteral() || value.isTripleTerm();
        };
        require(valid, "Invalid RDF 1.2 term for " + role);
        return value;
    }

    private Node render(String value, IRIx base) {
        require(NativeTerms.scalar(value), "Malformed Unicode in term");
        return checked(switch (kind) {
            case Literal -> NativeTerms.literal(value, datatype, language, direction);
            case BlankNode -> NodeFactory.createBlankNode("m" + HexFormat.of().formatHex(value.getBytes(UTF_8)));
            case IRI -> {
                IRIx iri = NativeTerms.iri(value, base != null);
                Node node = NativeTerms.uri(iri.isRelative() ? base.resolve(iri).str() : iri.str());
                require(role != Role.GRAPH || !Quad.isDefaultGraph(node), "Reserved graph name");
                yield node;
            }
        });
    }

    private Node direct(Object value, IRIx base, boolean dataset) {
        if (!(value instanceof Node node)) return render(lexical(value), base);
        if (!dataset) NativeTerms.validate(node);
        require(role != Role.GRAPH || dataset && reference.reference.equals("graph") || !Quad.isDefaultGraph(node),
                "Reserved graph name");
        if (declared != null) {
            require(switch (declared) {
                case IRI -> node.isURI();
                case BlankNode -> node.isBlank();
                case Literal -> node.isLiteral();
            }, "Record node conflicts with termType");
        }
        require(datatype == null || node.isLiteral() && datatype.equals(node.getLiteralDatatypeURI()),
                "Record node conflicts with datatype");
        require(language == null || node.isLiteral() && language.equals(node.getLiteralLanguage())
                        && Objects.equals(direction, NativeTerms.direction(node)),
                "Record node conflicts with language or direction");
        return checked(node);
    }

    private static String lexical(Object value) {
        if (value instanceof Node node) {
            NativeTerms.validate(node);
            if (node.isLiteral()) return node.getLiteralLexicalForm();
            if (node.isURI() && !Quad.isDefaultGraph(node)) return node.getURI();
            throw new IllegalArgumentException("Template variable needs an IRI or literal");
        }
        require(value != null && !(value instanceof java.util.Map<?, ?>) && !(value instanceof Iterable<?>)
                && !value.getClass().isArray(), "Scalar record field required");
        return value.toString();
    }

    // R2RML §7.3 uses RFC 3987 iunreserved, including ucschar but excluding private-use characters.
    private static boolean iunreserved(int c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                || "-._~".indexOf(c) >= 0
                || c >= 0xa0 && c <= 0xd7ff || c >= 0xf900 && c <= 0xfdcf || c >= 0xfdf0 && c <= 0xffef
                || (c >= 0x10000 && c <= 0xdfffd || c >= 0xe1000 && c <= 0xefffd) && (c & 0xffff) <= 0xfffd;
    }

    private static String iriSafe(String value) {
        require(NativeTerms.scalar(value), "Malformed Unicode in template substitution");
        var out = new StringBuilder();
        value.codePoints().forEach(c -> {
            if (iunreserved(c)) out.appendCodePoint(c);
            else ESCAPES.formatHex(out, Character.toString(c).getBytes(UTF_8));
        });
        return out.toString();
    }

    List<Node> evaluate(Record row, IRIx base) {
        if (constant != null) return List.of(constant);
        if (reference != null) {
            return reference.extract(row).stream()
                    .map(value -> direct(value, base, row instanceof QuadRecord)).toList();
        }
        List<String> prefixes = List.of("");
        for (Extractor part : template) {
            List<String> next = new ArrayList<>();
            for (Object value : part.extract(row)) {
                String fragment = lexical(value);
                if (kind == Kind.IRI && part instanceof ReferenceExtractor) fragment = iriSafe(fragment);
                for (String prefix : prefixes) next.add(prefix + fragment);
            }
            prefixes = next;
        }
        return prefixes.stream().map(v -> render(v, base)).toList();
    }
}
