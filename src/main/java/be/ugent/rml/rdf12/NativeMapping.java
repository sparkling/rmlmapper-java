package be.ugent.rml.rdf12;

import be.ugent.rml.Utils;
import be.ugent.rml.records.ReferenceFormulation;
import be.ugent.rml.rdf12.TermMap.Role;
import org.eclipse.rdf4j.model.*;

import java.util.*;

import static be.ugent.rml.NAMESPACES.*;

/**
 * Compile the opt-in subset before accessing any data. Do not merge maps with the same source
 * and subject: each subject star declaration owns a separate default reifier.
 */
final class NativeMapping {
    private static final Set<String> VOCABULARIES = Set.of(RML, RML2, RR);

    record Source(String path, String formulation, String iterator) {
        boolean dataset() { return formulation.equals(JsonLd13.PROFILE); }
        boolean csv() { return formulation.equals(ReferenceFormulation.CSV); }
        boolean jsonPath() { return formulation.equals(ReferenceFormulation.JSONPath); }
        boolean usesFields() { return csv() || jsonPath(); }
    }
    sealed interface Expression permits TermMap, Quote {}
    record Join(String child, String parent) {}
    enum Assertion { DEFAULT, ASSERTED, NON_ASSERTED }
    record Quote(Resource target, List<Join> joins, TermMap reifier, Assertion assertion) implements Expression {}
    record Pom(List<TermMap> predicates, List<Expression> objects, List<TermMap> graphs) {}
    record Rule(Resource name, Source source, Expression subject, List<TermMap> graphs, List<Pom> poms) {}

    private final Map<Resource, Fields> nodes = new LinkedHashMap<>();
    private final Map<Source, Set<String>> columns = new HashMap<>();
    final Map<Resource, Rule> rules = new LinkedHashMap<>();
    // Equal quote expressions in different rules can use different child sources.
    final Map<Quote, Source> joinSources = new IdentityHashMap<>();
    private final Set<Resource> asserted = new HashSet<>();
    private final Set<Resource> suppressed = new HashSet<>();
    private final Set<Resource> quoted = new HashSet<>();

    NativeMapping(Model model) {
        for (Statement statement : model) {
            require(statement.getContext() == null, "Expected a single mapping graph");
            IRI property = statement.getPredicate();
            Fields fields = nodes.computeIfAbsent(statement.getSubject(), ignored -> new Fields());
            if (property.stringValue().equals(RDF + "type")) {
                Value type = statement.getObject();
                require(type instanceof IRI iri && VOCABULARIES.contains(iri.getNamespace()),
                        "Expected an RML or R2RML type IRI");
                fields.types.add(((IRI) type).getLocalName());
            } else {
                require(VOCABULARIES.contains(property.getNamespace()), "Unsupported mapping property: " + property);
                String key = property.getLocalName();
                fields.add(key.equals("column") ? "reference" : key, statement.getObject());
            }
        }
        for (var entry : nodes.entrySet()) {
            Fields fields = entry.getValue();
            if (fields.has("logicalSource") || fields.has("logicalTable") || fields.typed("TriplesMap")
                    || fields.typed("NonAssertedTriplesMap") || fields.typed("AssertedTriplesMap")) {
                Resource name = entry.getKey();
                rules.put(name, rule(name, fields));
            }
        }
        require(!rules.isEmpty(), "Expected at least one triples map");
        for (Fields fields : nodes.values()) {
            require(fields.visited, "Unattached or unsupported mapping component");
        }
        Map<Resource, Integer> depths = new HashMap<>();
        for (Rule rule : rules.values()) depth(rule, new HashSet<>(), depths);
    }

    static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    boolean emits(Rule rule) {
        // Only an explicit assertion can also emit the target of a quotation.
        return asserted.contains(rule.name) || !quoted.contains(rule.name) && !suppressed.contains(rule.name);
    }

    Set<String> references(Source source) {
        return columns.computeIfAbsent(source, ignored -> new LinkedHashSet<>());
    }

    private Fields fields(Value resource) {
        Fields fields = nodes.get(resource);
        require(fields != null, "Missing mapping component");
        return fields;
    }

    private Rule rule(Resource name, Fields fields) {
        fields.only(Set.of("TriplesMap", "NonAssertedTriplesMap", "AssertedTriplesMap"),
                "logicalSource", "logicalTable", "subjectMap", "subject", "predicateObjectMap");
        require(fields.has("logicalSource") != fields.has("logicalTable"), "Expected one logical source");
        Source source = source(fields);
        if (fields.typed("NonAssertedTriplesMap")) suppressed.add(name);
        if (fields.typed("AssertedTriplesMap")) asserted.add(name);
        require(!suppressed.contains(name) || !asserted.contains(name), "Conflicting assertion types");
        require(fields.has("subject") != fields.has("subjectMap"), "Expected one subject or subjectMap");
        Expression subject;
        List<TermMap> graphs = new ArrayList<>();
        List<Pom> poms = new ArrayList<>();
        if (fields.has("subject")) {
            subject = TermMap.constant(Role.SUBJECT, fields.one("subject"));
        } else {
            Fields sm = fields(fields.one("subjectMap"));
            subject = expression(sm, Role.SUBJECT, source);
            if (subject instanceof Quote quote && quote.reifier == null) {
                require(name instanceof IRI, "Default reifier requires a named triples map");
            }
            graphs.addAll(graphs(sm, source));
            for (Value type : sm.all("class")) {
                require(type instanceof IRI, "Class must be an IRI");
                IRI typePredicate = org.eclipse.rdf4j.model.impl.SimpleValueFactory.getInstance().createIRI(RDF + "type");
                poms.add(new Pom(List.of(TermMap.constant(Role.PREDICATE, typePredicate)),
                        List.of(TermMap.constant(Role.OBJECT, type)), List.of()));
            }
        }
        for (Value pom : fields.all("predicateObjectMap")) {
            Fields parts = fields(pom);
            parts.only(Set.of("PredicateObjectMap"), "predicate", "predicateMap", "object", "objectMap", "graph", "graphMap");
            var predicates = ordinary(parts, "predicate", Role.PREDICATE, source);
            List<Expression> objects = new ArrayList<>();
            for (Value value : parts.all("object")) objects.add(TermMap.constant(Role.OBJECT, value));
            for (Value value : parts.all("objectMap")) objects.add(expression(fields(value), Role.OBJECT, source));
            require(!predicates.isEmpty() && !objects.isEmpty(), "Missing predicate or object");
            poms.add(new Pom(predicates, objects, graphs(parts, source)));
        }
        require(!poms.isEmpty() || subject instanceof Quote, "Missing predicate-object map");
        return new Rule(name, source, subject, graphs, poms);
    }

    private Source source(Fields rule) {
        if (rule.has("logicalTable")) {
            Fields table = fields(rule.one("logicalTable"));
            table.only(Set.of("LogicalTable", "BaseTableOrView"), "tableName");
            return new Source(table.requiredText("tableName"), ReferenceFormulation.RDBTable, null);
        }
        Fields fields = fields(rule.one("logicalSource"));
        fields.only(Set.of("LogicalSource"), "source", "referenceFormulation", "iterator");
        String path = fields.requiredText("source");
        require(!Utils.isRemoteFile(path), "Native mappings require local files");
        Value formulation = fields.one("referenceFormulation");
        require(formulation instanceof IRI, "Expected reference formulation IRI");
        String iri = formulation.stringValue();
        if (iri.equals(QL + "CSV")) iri = ReferenceFormulation.CSV;
        if (iri.equals(QL + "JSONPath")) iri = ReferenceFormulation.JSONPath;
        require(Set.of(ReferenceFormulation.CSV, ReferenceFormulation.JSONPath, JsonLd13.PROFILE).contains(iri),
                "Unsupported reference formulation");
        String iterator = fields.text("iterator");
        require(iri.equals(ReferenceFormulation.JSONPath) == (iterator != null), "Only JSONPath requires an iterator");
        return new Source(path, iri, iterator);
    }

    private List<TermMap> graphs(Fields fields, Source source) {
        return ordinary(fields, "graph", Role.GRAPH, source);
    }

    private List<TermMap> ordinary(Fields fields, String property, Role role, Source source) {
        List<TermMap> terms = new ArrayList<>();
        for (Value value : fields.all(property)) terms.add(TermMap.constant(role, value));
        for (Value value : fields.all(property + "Map")) {
            terms.add((TermMap) expression(fields(value), role, source));
        }
        return terms;
    }

    private Expression expression(Fields fields, Role role, Source source) {
        var types = Set.of("TermMap", role.mapType);
        if (fields.has("starMap")) {
            require(role == Role.SUBJECT || role == Role.OBJECT,
                    "RDF 1.2 Concepts §3.1: starMap outside a subject or object map");
            if (role == Role.SUBJECT) fields.only(types, "starMap", "graph", "graphMap", "class");
            else fields.only(types, "starMap");
            Fields star = fields(fields.one("starMap"));
            star.only(Set.of("StarMap"), "quotedTriplesMap", "nonAssertedTriplesMap", "assertedTriplesMap",
                    "joinCondition", "reifierMap");
            Value target = star.one("quotedTriplesMap");
            require(target instanceof Resource, "Expected resource for quotedTriplesMap");
            Assertion assertion = Assertion.DEFAULT;
            for (String marker : List.of("nonAssertedTriplesMap", "assertedTriplesMap")) {
                if (!star.has(marker)) continue;
                require(assertion == Assertion.DEFAULT, "Conflicting assertion markers");
                require(star.one(marker).equals(target), "Assertion target mismatch");
                assertion = marker.equals("nonAssertedTriplesMap") ? Assertion.NON_ASSERTED : Assertion.ASSERTED;
            }
            List<Join> joins = new ArrayList<>();
            for (Value value : star.all("joinCondition")) {
                Fields join = fields(value);
                join.only(Set.of("Join", "JoinCondition"), "child", "parent");
                joins.add(new Join(join.requiredText("child"), join.requiredText("parent")));
            }
            TermMap reifier = null;
            if (star.has("reifierMap")) {
                require(role == Role.SUBJECT, "reifierMap requires a subject starMap");
                reifier = (TermMap) expression(fields(star.one("reifierMap")), Role.REIFIER, source);
            }
            return new Quote((Resource) target, joins, reifier, assertion);
        }
        if (role == Role.SUBJECT) {
            fields.only(types, "constant", "reference", "template", "termType", "graph", "graphMap", "class");
        } else {
            fields.only(types, "constant", "reference", "template", "termType", "datatype", "language", "direction");
        }
        var term = new TermMap(role, fields, source);
        if (source.usesFields()) term.collectReferences(references(source));
        return term;
    }

    private int depth(Rule rule, Set<Resource> stack, Map<Resource, Integer> depths) {
        if (depths.containsKey(rule.name)) return depths.get(rule.name);
        require(stack.add(rule.name), "Cyclic quotedTriplesMap");
        require(stack.size() <= 65, "Excessive quote nesting");
        List<Expression> terms = new ArrayList<>(List.of(rule.subject));
        rule.poms.forEach(pom -> terms.addAll(pom.objects));
        int depth = 0;
        for (Expression expression : terms) {
            if (!(expression instanceof Quote quote)) continue;
            Rule target = rules.get(quote.target);
            require(target != null, "Unknown quotedTriplesMap");
            require(!(target.subject instanceof Quote), "RDF 1.2 Concepts §3.1: triple terms cannot be subjects");
            require(target.poms.size() == 1 && target.poms.getFirst().predicates.size() == 1
                    && target.poms.getFirst().objects.size() == 1, "Quoted map must define one triple");
            require(rule.source.equals(target.source) || !quote.joins.isEmpty(), "Cross-source starMap needs joinCondition");
            if (!quote.joins.isEmpty()) joinSources.put(quote, rule.source);
            for (Join join : quote.joins) {
                require(!rule.source.dataset() || QuadRecord.FIELDS.contains(join.child), "Unknown child reference");
                require(!target.source.dataset() || QuadRecord.FIELDS.contains(join.parent), "Unknown parent reference");
                if (rule.source.usesFields()) references(rule.source).add(join.child);
                if (target.source.usesFields()) references(target.source).add(join.parent);
            }
            // Resolve declarations for the whole mapping before opening any source.
            quoted.add(quote.target);
            if (quote.assertion == Assertion.ASSERTED) asserted.add(quote.target);
            if (quote.assertion == Assertion.NON_ASSERTED) suppressed.add(quote.target);
            require(!(asserted.contains(quote.target) && suppressed.contains(quote.target)),
                    "Conflicting assertion declarations for quoted map");
            depth = Math.max(depth, 1 + depth(target, stack, depths));
        }
        stack.remove(rule.name);
        require(depth <= 64, "Excessive quote nesting");
        depths.put(rule.name, depth);
        return depth;
    }

    /** Only vocabulary positions are normalized. Predicate values and constant IRIs remain data. */
    static final class Fields {
        private final Map<String, List<Value>> properties = new LinkedHashMap<>();
        private final Set<String> types = new HashSet<>();
        private boolean visited;

        Fields add(String key, Value value) {
            properties.computeIfAbsent(key, ignored -> new ArrayList<>()).add(value);
            return this;
        }

        void only(Set<String> allowedTypes, String... properties) {
            visited = true;
            require(allowedTypes.containsAll(types), "Unsupported or misplaced mapping type");
            var allowed = Set.of(properties);
            for (String key : this.properties.keySet()) {
                require(allowed.contains(key), "Unsupported or misplaced mapping property: " + key);
            }
        }

        boolean typed(String name) {
            return types.contains(name);
        }

        List<Value> all(String key) { return properties.getOrDefault(key, List.of()); }
        boolean has(String key) { return properties.containsKey(key); }

        Value one(String key) {
            List<Value> values = all(key);
            require(values.size() == 1, "Expected exactly one " + key);
            return values.getFirst();
        }

        Value optional(String key) { return has(key) ? one(key) : null; }

        String requiredText(String key) {
            Value value = one(key);
            require(value instanceof Literal literal && literal.getDatatype().stringValue().equals(NativeTerms.STRING)
                    && !value.stringValue().isEmpty(), "Expected nonempty string for " + key);
            return value.stringValue();
        }

        String text(String key) { return has(key) ? requiredText(key) : null; }

        String iri(String key) {
            if (!has(key)) return null;
            Value value = one(key);
            require(value instanceof IRI, "Expected IRI for " + key);
            return value.stringValue();
        }

        String vocabulary(String key) {
            if (!has(key)) return null;
            Value value = one(key);
            require(value instanceof IRI iri && VOCABULARIES.contains(iri.getNamespace()),
                    "Expected RML term for " + key);
            return ((IRI) value).getLocalName();
        }
    }
}
