package be.ugent.rml.rdf12;

import be.ugent.rml.NAMESPACES;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.irix.IRIx;
import org.apache.jena.langtagx.LangTagX;

import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

final class NativeTerms {
    static final String STRING = NAMESPACES.XSD + "string";
    static final String LANG = NAMESPACES.RDF + "langString";
    static final String DIR_LANG = NAMESPACES.RDF + "dirLangString";
    private static final Pattern BAD_IRI = Pattern.compile("[\\p{IsWhite_Space}\\p{Cc}]|%(?![0-9a-fA-F]{2})");

    private NativeTerms() {}

    static IRIx iri(String text, boolean allowRelative) {
        if (text.isEmpty() || BAD_IRI.matcher(text).find() || !scalar(text)) {
            throw new IllegalArgumentException("Invalid IRI");
        }
        IRIx result = IRIx.create(text);
        if (!text.equals(result.str()) || !allowRelative && (result.scheme() == null || result.isRelative())) {
            throw new IllegalArgumentException("Absolute IRI required");
        }
        return result;
    }

    static boolean scalar(String text) {
        return text.codePoints().noneMatch(c -> c >= 0xd800 && c <= 0xdfff);
    }

    static Node uri(String text) {
        return NodeFactory.createURI(iri(text, false).str());
    }

    // BCP 47 comparison is ASCII case-insensitive. Canonicalize only mapping tags.
    // The versioned dataset syntax still requires its prescribed wire spelling.
    static String mappingLanguage(String language) {
        if (language == null) return null;
        if (!language.matches("[a-zA-Z0-9-]+")) throw new IllegalArgumentException("Invalid language tag");
        String canonical = LangTagX.formatLanguageTag(language.toLowerCase(Locale.ROOT));
        if (canonical == null || !validLanguage(canonical) || !canonical.equalsIgnoreCase(language)) {
            throw new IllegalArgumentException("Invalid language tag");
        }
        return canonical;
    }

    // Grandfathered forms outside the ordinary language-tag production in RFC 5646 §2.1.
    private static final Set<String> IRREGULAR = Set.of("en-gb-oed", "i-ami", "i-bnn", "i-default",
            "i-enochian", "i-hak", "i-klingon", "i-lux", "i-mingo", "i-navajo", "i-pwn", "i-tao",
            "i-tay", "i-tsu", "sgn-be-fr", "sgn-be-nl", "sgn-ch-de");
    private static final Pattern SUBTAG = Pattern.compile("[a-z0-9]{1,8}");
    private static final Pattern VARIANT = Pattern.compile("[a-z0-9]{5,8}|[0-9][a-z0-9]{3}");

    static boolean validLanguage(String language) {
        if (language.isEmpty() || !LangTagX.checkLanguageTag(language)
                || !language.equals(LangTagX.formatLanguageTag(language))) return false;
        // Locale.Builder on Java 21 rejects valid numeric extension singletons such as en-9-abc.
        String tag = language.toLowerCase(Locale.ROOT);
        if (IRREGULAR.contains(tag)) return true;
        String[] parts = tag.split("-", -1);
        for (String part : parts) if (!SUBTAG.matcher(part).matches()) return false;
        if (parts[0].equals("x")) return parts.length > 1;
        if (!parts[0].matches("[a-z]{2,8}")) return false;
        int index = 1;
        if (parts[0].length() <= 3) {
            while (index < parts.length && index <= 3 && parts[index].matches("[a-z]{3}")) index++;
        }
        if (index < parts.length && parts[index].matches("[a-z]{4}")) index++;
        if (index < parts.length && parts[index].matches("[a-z]{2}|[0-9]{3}")) index++;

        var variants = new HashSet<String>();
        while (index < parts.length && VARIANT.matcher(parts[index]).matches()) {
            if (!variants.add(parts[index++])) return false;
        }
        var singletons = new HashSet<String>();
        while (index < parts.length) {
            String key = parts[index++];
            if (key.equals("x")) return index < parts.length;
            if (key.length() != 1 || !singletons.add(key)) return false;
            if (index == parts.length || parts[index].length() == 1) return false;
            while (index < parts.length && parts[index].length() > 1) index++;
        }
        return true;
    }

    static String direction(Node node) {
        var dir = node.getLiteralBaseDirection();
        return dir == null ? null : dir.direction();
    }

    static boolean absolute(String value) {
        if (value == null) return false;
        try {
            iri(value, false);
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    static boolean validLiteral(Node node) {
        String lex = node.getLiteralLexicalForm();
        String lang = node.getLiteralLanguage();
        String dt = node.getLiteralDatatypeURI();
        String dir = direction(node);
        if (!node.isConcrete() || lex == null || !scalar(lex) || lang == null) return false;
        if (lang.isEmpty()) return dir == null && !LANG.equals(dt) && !DIR_LANG.equals(dt) && absolute(dt);
        if (!validLanguage(lang)) return false;
        return dir == null ? LANG.equals(dt) : DIR_LANG.equals(dt) && (dir.equals("ltr") || dir.equals("rtl"));
    }

    private static boolean resource(Node node) {
        return node != null && (node.isBlank() || node.isURI() && absolute(node.getURI())) && node.isConcrete();
    }

    /** Validate caller-supplied terms before they enter result sets, template rendering or join indexes. */
    static void validate(Node node) {
        while (node != null && node.isTripleTerm()) {
            var triple = node.getTriple();
            if (!resource(triple.getSubject()) || !resource(triple.getPredicate()) || !triple.getPredicate().isURI()) {
                throw new IllegalArgumentException("Invalid subject or predicate inside a triple term");
            }
            node = triple.getObject();
        }
        if (!resource(node) && !(node != null && node.isLiteral() && validLiteral(node))) {
            throw new IllegalArgumentException("Invalid RDF term in record");
        }
    }

    static Node literal(String lexical, String datatype, String language, String direction) {
        if (!scalar(lexical) || language != null && (datatype != null || !validLanguage(language))
                || direction != null && (language == null || !direction.equals("ltr") && !direction.equals("rtl"))
                || LANG.equals(datatype) || DIR_LANG.equals(datatype)) {
            throw new IllegalArgumentException("Invalid literal");
        }
        Node result;
        String expected;
        if (language == null) {
            expected = datatype == null ? STRING : iri(datatype, false).str();
            result = NodeFactory.createLiteralDT(lexical, TypeMapper.getInstance().getSafeTypeByName(expected));
        } else if (direction == null) {
            expected = LANG;
            result = NodeFactory.createLiteralLang(lexical, language);
        } else {
            expected = DIR_LANG;
            result = NodeFactory.createLiteralDirLang(lexical, language, direction);
        }
        if (!lexical.equals(result.getLiteralLexicalForm()) || !expected.equals(result.getLiteralDatatypeURI())
                || !Objects.requireNonNullElse(language, "").equals(result.getLiteralLanguage())
                || !Objects.equals(direction, direction(result))) {
            throw new IllegalStateException("Literal lost lexical identity");
        }
        return result;
    }
}
