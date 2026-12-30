package be.ugent.rml.rdf12;

import be.ugent.idlab.knows.dataio.access.LocalFileAccess;
import be.ugent.idlab.knows.dataio.record.Record;
import be.ugent.idlab.knows.dataio.record.RecordValue;
import be.ugent.rml.records.ReferenceFormulationRecordFactory;
import org.apache.jena.graph.Node;
import org.apache.jena.riot.RiotException;
import org.apache.jena.sparql.core.Quad;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Map;
import java.util.Set;

/** Direct references are RDF terms, including recursively structured objects. */
final class QuadRecord extends Record {
    static final Set<String> FIELDS = Set.of("graph", "subject", "predicate", "object");
    private final Quad quad;

    private QuadRecord(Quad quad) {
        this.quad = quad;
    }

    Quad quad() {
        return quad;
    }

    static ReferenceFormulationRecordFactory factory(String base, Map<String, byte[]> contexts,
                                                      Map<String, String> sha256) {
        return (access, source, store) -> {
            if (!(access instanceof LocalFileAccess file)) throw new IllegalArgumentException("Local dataset required");
            // LocalFileAccess.getInputStream() discards a BOM before the profile can check the bytes.
            try (InputStream stream = Files.newInputStream(file.getPath())) {
                return JsonLd13.read(stream, base, contexts, sha256).stream().<Record>map(QuadRecord::new).toList();
            } catch (IOException ex) {
                throw new RiotException("JSONLD13-V1 IO doc#", ex);
            }
        };
    }

    @Override
    public RecordValue get(String reference) {
        Node value = switch (reference) {
            case "graph" -> quad.getGraph();
            case "subject" -> quad.getSubject();
            case "predicate" -> quad.getPredicate();
            case "object" -> quad.getObject();
            default -> throw new IllegalArgumentException("Unknown dataset reference: " + reference);
        };
        return RecordValue.ok(value);
    }
}
