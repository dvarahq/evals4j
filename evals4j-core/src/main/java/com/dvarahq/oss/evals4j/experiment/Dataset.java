package com.dvarahq.oss.evals4j.experiment;

import com.dvarahq.oss.evals4j.internal.Json;
import com.dvarahq.oss.evals4j.result.Score;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.dataformat.csv.CsvMapper;
import com.fasterxml.jackson.dataformat.csv.CsvParser;
import com.fasterxml.jackson.dataformat.csv.CsvSchema;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The cases an {@link Experiment} runs, in a fixed order.
 *
 * <p>Load one from a file, or build one in code:
 *
 * <pre>{@code
 * Dataset dataset = Dataset.fromJsonLines(Path.of("evals/capitals.jsonl"));
 * Dataset inCode = Dataset.of(
 *         DatasetCase.of("fr", "What is the capital of France?", "Paris"),
 *         DatasetCase.of("jp", "What is the capital of Japan?", "Tokyo"));
 * }</pre>
 *
 * <p>Both file formats use the same field names: {@value #ID}, {@value #INPUTS},
 * {@value #REFERENCE_OUTPUTS} and {@value #CONTEXT}. Human labels, for {@link JudgeCalibration}, are
 * a {@value #LABELS} object keyed by feedback key in JSON Lines,
 * {@code "labels": {"correctness": true}}, and one column per key named
 * {@value #LABEL_COLUMN_PREFIX}{@code <key>} in CSV. A label is {@code true}, {@code false} or a
 * number. Every other field is kept as the case's metadata. Ids must be present and unique, because a comparison between two runs matches cases by
 * id; a duplicate would make that match ambiguous, so it fails the load rather than the comparison.
 */
public final class Dataset {

    public static final String ID = "id";
    public static final String INPUTS = "inputs";
    public static final String REFERENCE_OUTPUTS = "reference_outputs";
    public static final String CONTEXT = "context";
    public static final String LABELS = "labels";

    /** In CSV, where a JSON object cannot go, each label is its own column: {@code label.correctness}. */
    public static final String LABEL_COLUMN_PREFIX = "label.";

    private static final Set<String> KNOWN_FIELDS = Set.of(ID, INPUTS, REFERENCE_OUTPUTS, CONTEXT, LABELS);

    private final List<DatasetCase> cases;

    private Dataset(List<DatasetCase> cases) {
        Set<String> seen = new HashSet<>();
        for (DatasetCase c : cases) {
            if (!seen.add(c.id())) {
                throw new IllegalArgumentException("Dataset case id \"" + c.id() + "\" appears more than once");
            }
        }
        this.cases = List.copyOf(cases);
    }

    public static Dataset of(DatasetCase... cases) {
        return new Dataset(List.of(cases));
    }

    public static Dataset of(List<DatasetCase> cases) {
        return new Dataset(cases);
    }

    public List<DatasetCase> cases() {
        return cases;
    }

    public int size() {
        return cases.size();
    }

    /**
     * Reads one JSON object per line. Values keep their JSON shape: {@code inputs} may be a string
     * or an object, {@code context} a string or a list of passages. Blank lines are skipped.
     *
     * <pre>{@code
     * {"id": "fr", "inputs": "What is the capital of France?", "reference_outputs": "Paris"}
     * {"id": "rag-1", "inputs": "...", "context": ["passage one", "passage two"], "tag": "hard"}
     * }</pre>
     */
    public static Dataset fromJsonLines(Path source) {
        List<String> lines = readLines(source);
        List<DatasetCase> cases = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.isEmpty()) {
                continue;
            }
            String where = source + " line " + (i + 1);
            JsonNode row;
            try {
                row = Json.read(line);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Could not parse " + where + " as JSON", e);
            }
            if (!row.isObject()) {
                throw new IllegalArgumentException(where + " is not a JSON object");
            }
            Map<String, Object> fields = new LinkedHashMap<>();
            row.fields().forEachRemaining(field ->
                    fields.put(field.getKey(), Json.MAPPER.convertValue(field.getValue(), Object.class)));
            cases.add(toCase(fields, where));
        }
        return new Dataset(cases);
    }

    /**
     * Reads a CSV file with a header row. Every value is a string, and an empty cell is absent.
     *
     * <p>A {@code context} cell is one passage. To give several, write them as a JSON array of
     * strings in the cell, {@code ["passage one","passage two"]}; a cell that does not parse as one is
     * taken as a single passage, brackets and all. For structured inputs, use JSON Lines.
     */
    public static Dataset fromCsv(Path source) {
        CsvMapper mapper = new CsvMapper();
        CsvSchema schema = CsvSchema.emptySchema().withHeader();
        List<DatasetCase> cases = new ArrayList<>();
        try (Reader reader = Files.newBufferedReader(source, StandardCharsets.UTF_8);
                MappingIterator<Map<String, String>> rows = mapper
                        .readerForMapOf(String.class)
                        .with(schema)
                        .with(CsvParser.Feature.FAIL_ON_MISSING_HEADER_COLUMNS)
                        .readValues(reader)) {
            int row = 1;
            while (rows.hasNext()) {
                row++;
                Map<String, Object> fields = new LinkedHashMap<>();
                rows.next().forEach((name, value) ->
                        fields.put(name, value == null || value.isEmpty() ? null : value));
                Object context = fields.get(CONTEXT);
                if (context instanceof String text) {
                    fields.put(CONTEXT, passages(text));
                }
                cases.add(toCase(fields, source + " row " + row));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the dataset " + source, e);
        } catch (RuntimeException e) {
            if (e instanceof IllegalArgumentException) {
                throw e;
            }
            throw new IllegalArgumentException("Could not parse " + source + " as CSV", e);
        }
        return new Dataset(cases);
    }

    /** A JSON array of strings is a list of passages; anything else is one passage, verbatim. */
    private static Object passages(String cell) {
        String trimmed = cell.strip();
        if (!trimmed.startsWith("[")) {
            return cell;
        }
        try {
            JsonNode node = Json.read(trimmed);
            if (!node.isArray()) {
                return cell;
            }
            List<String> passages = new ArrayList<>();
            for (Iterator<JsonNode> it = node.elements(); it.hasNext(); ) {
                JsonNode passage = it.next();
                if (!passage.isTextual()) {
                    return cell;
                }
                passages.add(passage.asText());
            }
            return List.copyOf(passages);
        } catch (RuntimeException e) {
            return cell;
        }
    }

    private static DatasetCase toCase(Map<String, Object> fields, String where) {
        Object id = fields.get(ID);
        if (id == null || id.toString().isBlank()) {
            throw new IllegalArgumentException(where + " has no \"" + ID + "\"");
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        Map<String, Score> labels = new LinkedHashMap<>();
        Object labelObject = fields.get(LABELS);
        if (labelObject instanceof Map<?, ?> map) {
            map.forEach((key, value) -> {
                if (value != null) {
                    labels.put(key.toString(), label(value, where, key.toString()));
                }
            });
        } else if (labelObject != null) {
            throw new IllegalArgumentException(
                    where + ": \"" + LABELS + "\" must be an object keyed by feedback key, such as"
                            + " {\"correctness\": true}");
        }
        fields.forEach((name, value) -> {
            if (name.startsWith(LABEL_COLUMN_PREFIX) && name.length() > LABEL_COLUMN_PREFIX.length()) {
                String key = name.substring(LABEL_COLUMN_PREFIX.length());
                if (value != null) {
                    labels.put(key, label(value, where, key));
                }
            } else if (!KNOWN_FIELDS.contains(name)) {
                metadata.put(name, value);
            }
        });
        return new DatasetCase(id.toString(), fields.get(INPUTS), fields.get(REFERENCE_OUTPUTS),
                fields.get(CONTEXT), metadata, labels);
    }

    /** A label is a verdict or a number; CSV gives both as text, so a numeric string is read as one. */
    private static Score label(Object value, String where, String key) {
        try {
            if (value instanceof String text && !"true".equalsIgnoreCase(text) && !"false".equalsIgnoreCase(text)) {
                return Score.of(Double.parseDouble(text.strip()));
            }
            return Score.coerce(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    where + ": the label for \"" + key + "\" is " + value + ", but must be true, false or a number", e);
        }
    }

    private static List<String> readLines(Path source) {
        try {
            return Files.readAllLines(source, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the dataset " + source, e);
        }
    }
}
