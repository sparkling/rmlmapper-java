package be.ugent.rml.cli;

import be.ugent.rml.Executor;
import be.ugent.rml.rdf12.JsonLd13;
import be.ugent.rml.store.RDF4JStore;
import org.apache.commons.cli.CommandLine;
import org.apache.commons.cli.Option;
import org.apache.jena.riot.RDFFormat;
import org.apache.jena.riot.system.StreamRDFWriter;
import org.apache.jena.sparql.core.Quad;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

final class Rdf12Command {
    private Rdf12Command() {}

    static void run(CommandLine line, String basePath) throws Exception {
        var seen = new HashSet<String>();
        for (Option option : line.getOptions()) {
            String key = option.getLongOpt();
            if (!Set.of("rdf12", "mappingfile", "outputfile", "serialization", "base-iri").contains(key)
                    || !seen.add(key)) {
                throw new IllegalArgumentException("Unsupported or repeated --rdf12 option: " + key);
            }
        }
        String[] mappings = line.getOptionValues("m");
        if (mappings == null || mappings.length != 1 || !line.getArgList().isEmpty()) {
            throw new IllegalArgumentException("--rdf12 requires exactly one Turtle mapping file (-m)");
        }
        String format = line.getOptionValue("s", "nquads");
        if (!format.equals("nquads") && !format.equals("jsonld13")) {
            throw new IllegalArgumentException("--rdf12 supports nquads and jsonld13");
        }
        Path directory = Path.of(basePath).toAbsolutePath().normalize();
        Path file = directory.resolve(mappings[0]).normalize();
        var store = new RDF4JStore();
        store.read(Files.newInputStream(file), file.toUri().toString(), org.eclipse.rdf4j.rio.RDFFormat.TURTLE);
        Set<Quad> result = Executor.executeRdf12(store, directory.toString(), file.getParent().toString(),
                line.getOptionValue("b"));
        byte[] bytes = format.equals("jsonld13") ? JsonLd13.write(result) : nquads(result);
        if (line.hasOption("o")) {
            Files.write(directory.resolve(line.getOptionValue("o")).normalize(), bytes);
        } else {
            System.out.write(bytes);
            if (System.out.checkError()) throw new IOException("RDF output failed");
        }
    }

    private static byte[] nquads(Set<Quad> result) {
        var out = new ByteArrayOutputStream();
        var writer = StreamRDFWriter.getWriterStream(out, RDFFormat.NQUADS_UTF8);
        writer.start();
        writer.version("1.2");
        result.forEach(writer::quad);
        writer.finish();
        return out.toByteArray();
    }
}
