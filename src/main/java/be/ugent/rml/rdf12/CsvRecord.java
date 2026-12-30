package be.ugent.rml.rdf12;

import be.ugent.idlab.knows.dataio.access.LocalFileAccess;
import be.ugent.idlab.knows.dataio.record.Record;
import be.ugent.idlab.knows.dataio.record.RecordValue;
import org.apache.commons.csv.CSVException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.csv.DuplicateHeaderMode;

import java.io.*;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static be.ugent.rml.rdf12.NativeMapping.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Native CSV references are literal, case-sensitive header names, including in joins. */
final class CsvRecord extends Record {
    private static final CSVFormat FORMAT = CSVFormat.RFC4180.builder()
            .setHeader().setDuplicateHeaderMode(DuplicateHeaderMode.DISALLOW).get();
    private final CSVRecord row;

    private CsvRecord(CSVRecord row) {
        this.row = row;
    }

    static List<Record> read(LocalFileAccess file, Set<String> references) throws IOException {
        List<Record> records = new ArrayList<>();
        try (var input = file.getInputStream();
             var reader = new StrictQuotes(new InputStreamReader(input, UTF_8.newDecoder()));
             var parser = FORMAT.parse(reader)) {
            var headers = parser.getHeaderMap();
            require(!headers.isEmpty(), "Missing CSV header");
            // Check even when there are no records or a join finds no matching rows.
            for (String ref : references) require(headers.containsKey(ref), "Missing CSV column: " + ref);
            for (var row : parser) {
                require(row.isConsistent(), "Wrong field count in CSV record " + row.getRecordNumber());
                records.add(new CsvRecord(row));
            }
        } catch (UncheckedIOException | CSVException | CharacterCodingException ex) {
            throw new IllegalArgumentException("Malformed CSV or invalid UTF-8", ex);
        }
        return records;
    }

    @Override public RecordValue get(String reference) {
        return RecordValue.ok(row.get(reference));
    }

    // Commons CSV also accepts quotes inside unquoted fields and whitespace after a closing quote.
    // Reject both without changing any characters supplied to the parser.
    private static final class StrictQuotes extends FilterReader {
        private enum State { START, UNQUOTED, QUOTED, AFTER_QUOTE }
        private State state = State.START;

        StrictQuotes(Reader reader) { super(reader); }

        @Override public int read() throws IOException {
            int c = super.read();
            if (c != -1) check((char) c);
            return c;
        }

        @Override public int read(char[] buffer, int offset, int length) throws IOException {
            int count = super.read(buffer, offset, length);
            for (int i = offset; i < offset + count; i++) check(buffer[i]);
            return count;
        }

        private void check(char c) {
            if (state == State.QUOTED) {
                if (c == '"') state = State.AFTER_QUOTE;
            } else if (c == '"') {
                require(state != State.UNQUOTED, "Quote inside unquoted CSV field");
                state = State.QUOTED;
            } else if (c == ',' || c == '\r' || c == '\n') {
                state = State.START;
            } else {
                require(state != State.AFTER_QUOTE, "Unexpected character after closing CSV quote");
                state = State.UNQUOTED;
            }
        }
    }
}
