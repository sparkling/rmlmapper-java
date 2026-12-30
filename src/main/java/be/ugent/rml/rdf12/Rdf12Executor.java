package be.ugent.rml.rdf12;

import be.ugent.idlab.knows.dataio.access.LocalFileAccess;
import be.ugent.idlab.knows.dataio.record.Record;
import be.ugent.rml.NAMESPACES;
import be.ugent.rml.extractor.ReferenceExtractor;
import be.ugent.rml.records.RecordsFactory;
import be.ugent.rml.records.ReferenceFormulation;
import be.ugent.rml.store.RDF4JStore;
import be.ugent.rml.store.SimpleQuadStore;
import be.ugent.rml.term.Literal;
import be.ugent.rml.term.NamedNode;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.irix.IRIx;
import org.apache.jena.sparql.core.Quad;
import org.eclipse.rdf4j.model.Resource;

import java.util.*;

import static be.ugent.rml.rdf12.NativeMapping.*;

/**
 * Strict, in-memory RML execution using Jena RDF 1.2 terms. Each call has an isolated source
 * cache, join indexes, blank scope and result set. RDF4J is used only for the mapping graph.
 */
public final class Rdf12Executor {
    private static final Object DEFAULT_GRAPH_KEY = new Object();
    private static final Node REIFIES = NodeFactory.createURI(NAMESPACES.RDF + "reifies");
    private final NativeMapping mapping;
    private final IRIx base;
    private final Reifiers reifiers = new Reifiers();
    private final Map<Source, List<Record>> sources = new LinkedHashMap<>();
    private final Map<Quote, Map<Record, List<Record>>> joined = new IdentityHashMap<>();
    private final Map<Resource, IdentityHashMap<Record, Set<Node>>> propositions = new HashMap<>();
    private final Set<Quad> output = new LinkedHashSet<>();

    private Rdf12Executor(RDF4JStore store, String baseIRI) {
        mapping = new NativeMapping(store.getModel());
        if (baseIRI == null) {
            base = null;
        } else if (mapping.rules.values().stream().anyMatch(rule -> rule.source().dataset())) {
            base = JsonLd13.suppliedBase(baseIRI);
        } else {
            base = NativeTerms.iri(baseIRI, false);
        }
    }

    /**
     * Execute all maps. Optional external tables are addressed by rr:tableName. Context data
     * and lowercase SHA-256 pins are caller-supplied offline resources for the JSON-LD profile.
     */
    public static Set<Quad> execute(RDF4JStore store, String basePath, String mappingPath, String baseIRI,
                                    Map<String, List<Record>> tables, Map<String, byte[]> contexts,
                                    Map<String, String> sha256) throws Exception {
        var engine = new Rdf12Executor(store, baseIRI);
        var records = new RecordsFactory(basePath, mappingPath,
                Map.of(JsonLd13.PROFILE, QuadRecord.factory(baseIRI, contexts, sha256)));
        for (Rule rule : engine.mapping.rules.values()) {
            Source source = rule.source();
            if (engine.sources.containsKey(source)) continue;
            List<Record> rows;
            if (source.formulation().equals(ReferenceFormulation.RDBTable)) {
                require(tables.containsKey(source.path()), "No records supplied for logical table " + source.path());
                rows = List.copyOf(tables.get(source.path()));
            } else if (source.jsonPath()) {
                rows = StrictJsonPath.read(new LocalFileAccess(source.path(), basePath), source.iterator(),
                        engine.mapping.references(source));
            } else if (source.csv()) {
                rows = CsvRecord.read(new LocalFileAccess(source.path(), basePath), engine.mapping.references(source));
            } else {
                rows = records(records, source);
            }
            if (source.dataset()) {
                engine.reifiers.remember(source.path(), rows.stream().map(row -> ((QuadRecord) row).quad()).toList());
            }
            engine.sources.put(source, rows);
        }
        engine.mapping.joinSources.forEach(engine::prepareJoin);
        for (Rule rule : engine.mapping.rules.values()) {
            if (engine.mapping.emits(rule)) {
                for (Record row : engine.sources.get(rule.source())) engine.emit(rule, row);
            }
        }
        return Collections.unmodifiableSet(engine.output);
    }

    // Pass a normalized logical source to the same access and record factories used by Executor.
    private static List<Record> records(RecordsFactory factory, Source source) throws Exception {
        var store = new SimpleQuadStore();
        var map = new NamedNode("urn:rml:map");
        var logical = new NamedNode("urn:rml:source");
        store.addQuad(map, new NamedNode(NAMESPACES.RML2 + "logicalSource"), logical);
        store.addQuad(logical, new NamedNode(NAMESPACES.RML2 + "source"), new Literal(source.path()));
        store.addQuad(logical, new NamedNode(NAMESPACES.RML2 + "referenceFormulation"), new NamedNode(source.formulation()));
        return factory.createRecords(map, store);
    }

    private void emit(Rule rule, Record row) {
        Set<Node> subjects = new LinkedHashSet<>();
        if (rule.subject() instanceof Quote quote) {
            Set<Node> graphs = destinations(rule.graphs(), List.of(), row);
            for (Node proposition : quote(quote, row)) {
                List<Node> owners = quote.reifier() == null
                        ? List.of(reifiers.defaultReifier(rule.name().stringValue(), proposition))
                        : quote.reifier().evaluate(row, base);
                for (Node owner : owners) {
                    subjects.add(owner);
                    for (Node graph : graphs) output.add(new Quad(graph, owner, REIFIES, proposition));
                }
            }
        } else {
            subjects.addAll(((TermMap) rule.subject()).evaluate(row, base));
        }
        if (subjects.isEmpty()) return;
        for (Pom pom : rule.poms()) {
            Set<Node> graphs = destinations(rule.graphs(), pom.graphs(), row);
            Set<Node> predicates = evaluate(pom.predicates(), row);
            for (Expression expression : pom.objects()) {
                for (Node object : objects(expression, row)) {
                    for (Node subject : subjects) {
                        for (Node predicate : predicates) {
                            for (Node graph : graphs) output.add(new Quad(graph, subject, predicate, object));
                        }
                    }
                }
            }
        }
    }

    private Set<Node> destinations(List<TermMap> subjectGraphs, List<TermMap> localGraphs, Record row) {
        if (subjectGraphs.isEmpty() && localGraphs.isEmpty()) return Set.of(Quad.defaultGraphNodeGenerated);
        Set<Node> result = evaluate(subjectGraphs, row);
        result.addAll(evaluate(localGraphs, row));
        return result;
    }

    private Set<Node> evaluate(List<TermMap> terms, Record row) {
        Set<Node> result = new LinkedHashSet<>();
        for (TermMap term : terms) result.addAll(term.evaluate(row, base));
        return result;
    }

    private Collection<Node> objects(Expression expression, Record row) {
        return switch (expression) {
            case Quote quote -> quote(quote, row);
            case TermMap ordinary -> ordinary.evaluate(row, base);
        };
    }

    private Set<Node> quote(Quote ref, Record row) {
        Rule target = mapping.rules.get(ref.target());
        var cache = propositions.computeIfAbsent(target.name(), ignored -> new IdentityHashMap<>());
        Set<Node> results = new LinkedHashSet<>();
        List<Record> matches = ref.joins().isEmpty() ? List.of(row) : joined.get(ref).get(row);
        for (Record match : matches) {
            results.addAll(cache.computeIfAbsent(match, r -> construct(target, r)));
        }
        return results;
    }

    // A quoted map supplies exactly one SPO expression, independent of its assertion graphs.
    private Set<Node> construct(Rule rule, Record row) {
        Pom pom = rule.poms().getFirst();
        var subjects = ((TermMap) rule.subject()).evaluate(row, base);
        var predicates = pom.predicates().getFirst().evaluate(row, base);
        var objects = objects(pom.objects().getFirst(), row);
        Set<Node> terms = new LinkedHashSet<>();
        for (Node s : subjects) {
            for (Node p : predicates) {
                for (Node o : objects) terms.add(NodeFactory.createTripleTerm(s, p, o));
            }
        }
        return terms;
    }

    // Check both sides even if the opposite source is empty or supplies only null keys.
    // Children with the same key share one list of matching parent records.
    private void prepareJoin(Quote ref, Source childSource) {
        Source parentSource = mapping.rules.get(ref.target()).source();
        Map<List<Object>, List<Record>> index = new HashMap<>();
        for (Record parent : sources.get(parentSource)) {
            List<Object> key = key(ref.joins(), parent, true);
            if (key != null) index.computeIfAbsent(key, ignored -> new ArrayList<>()).add(parent);
        }
        Map<Record, List<Record>> matches = new IdentityHashMap<>();
        for (Record child : sources.get(childSource)) {
            List<Object> key = key(ref.joins(), child, false);
            matches.put(child, key == null ? List.of() : index.getOrDefault(key, List.of()));
        }
        joined.put(ref, matches);
    }

    // All join conditions must hold on the same parent row. No delimiter-based key collisions.
    private static List<Object> key(List<Join> joins, Record row, boolean parent) {
        List<Object> values = new ArrayList<>();
        for (Join join : joins) {
            String ref = parent ? join.parent() : join.child();
            boolean stripQuotes = !(row instanceof CsvRecord || row instanceof StrictJsonPath);
            var value = new ReferenceExtractor(ref, stripQuotes, true).extract(row);
            if (value.isEmpty()) continue;
            require(value.size() == 1, "Join fields must be scalar");
            Object part = value.getFirst();
            if (part == null) continue;
            require(!(part instanceof Map<?, ?>) && !(part instanceof Iterable<?>) && !part.getClass().isArray(),
                    "Join fields must be scalar");
            if (part instanceof StrictJsonPath.Numeric number) part = number.joinKey();
            if (part instanceof Node node && !(row instanceof QuadRecord)) NativeTerms.validate(node);
            if (row instanceof QuadRecord && ref.equals("graph") && Quad.isDefaultGraph((Node) part)) {
                part = DEFAULT_GRAPH_KEY;
            }
            // A plain text column can join an xsd:string, never an IRI or differently typed literal.
            values.add(part instanceof String s ? NodeFactory.createLiteralString(s) : part);
        }
        // A missing component prevents a match only after all other components are checked.
        return values.size() == joins.size() ? values : null;
    }
}
