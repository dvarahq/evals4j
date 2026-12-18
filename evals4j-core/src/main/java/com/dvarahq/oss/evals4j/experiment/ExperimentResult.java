package com.dvarahq.oss.evals4j.experiment;

import com.dvarahq.oss.evals4j.internal.Json;
import com.dvarahq.oss.evals4j.result.Score;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What one {@link Experiment} run produced: a row per case, in dataset order, and the means per
 * scorer.
 *
 * <p>{@link #writeJson} saves it and {@link #readJson} loads it back, so a later run can be compared
 * against it with {@link ExperimentComparison}. The file records its schema version,
 * {@value #SCHEMA_VERSION}, and the reader refuses any other: a result file is loaded on purpose, to compare against,
 * and silently misreading one would produce a wrong comparison rather than a visible failure.
 */
public final class ExperimentResult {

    /**
     * Bumped only if the JSON shape changes incompatibly; a reader ignores fields it does not know.
     * {@link #readJson} reads only this version, so a bump must teach it to migrate the old one.
     */
    public static final int SCHEMA_VERSION = 1;

    /**
     * One score a case received, under the scorer's feedback key.
     *
     * @param usage the judge tokens the score cost, or {@code null} when the scorer reported none
     */
    public record ScoreEntry(String key, Score score, String comment, JudgeUsage usage) {
        public ScoreEntry {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(score, "score");
        }

        public ScoreEntry(String key, Score score, String comment) {
            this(key, score, comment, null);
        }
    }

    /**
     * One case's outcome.
     *
     * @param id the dataset case's id
     * @param output what the application answered; may be {@code null}, including when it failed
     * @param scores one entry per feedback key; empty when the case failed
     * @param error why the case failed, or {@code null} when it did not
     * @param durationMillis time spent on the case, the application call and its scoring together
     */
    public record CaseResult(
            String id, Object output, List<ScoreEntry> scores, String error, long durationMillis) {

        public CaseResult {
            Objects.requireNonNull(id, "id");
            scores = scores == null ? List.of() : List.copyOf(scores);
        }

        public boolean failed() {
            return error != null;
        }

        /** The score under {@code key}, or {@code null} if this case has none. */
        public ScoreEntry score(String key) {
            for (ScoreEntry entry : scores) {
                if (entry.key().equals(key)) {
                    return entry;
                }
            }
            return null;
        }
    }

    private final String name;
    private final Instant startedAt;
    private final List<CaseResult> cases;

    public ExperimentResult(String name, Instant startedAt, List<CaseResult> cases) {
        this.name = Objects.requireNonNull(name, "name");
        this.startedAt = Objects.requireNonNull(startedAt, "startedAt");
        this.cases = List.copyOf(cases);
    }

    public String name() {
        return name;
    }

    public Instant startedAt() {
        return startedAt;
    }

    public List<CaseResult> cases() {
        return cases;
    }

    /**
     * The judge tokens the scores report, summed over every case, or {@code null} when none reports
     * any. Scores without usage add nothing, so this understates the cost when some judges are silent.
     */
    public JudgeUsage judgeUsage() {
        JudgeUsage total = null;
        for (CaseResult c : cases) {
            for (ScoreEntry entry : c.scores()) {
                if (entry.usage() != null) {
                    total = total == null ? entry.usage() : total.plus(entry.usage());
                }
            }
        }
        return total;
    }

    public int failedCount() {
        return (int) cases.stream().filter(CaseResult::failed).count();
    }

    /**
     * Mean score per feedback key over the cases that did not fail, in first-seen order. A failed case
     * has no score, so counting it as zero would blame the scorer for an application error; the
     * failures are counted on their own instead.
     */
    public Map<String, Double> means() {
        Map<String, double[]> sums = new LinkedHashMap<>();
        for (CaseResult c : cases) {
            for (ScoreEntry entry : c.scores()) {
                double[] sum = sums.computeIfAbsent(entry.key(), key -> new double[2]);
                sum[0] += entry.score().doubleValue();
                sum[1]++;
            }
        }
        Map<String, Double> means = new LinkedHashMap<>();
        sums.forEach((key, sum) -> means.put(key, sum[0] / sum[1]));
        return means;
    }

    public void writeJson(Path destination) {
        ObjectNode root = Json.object();
        root.put("schema", SCHEMA_VERSION);
        root.put("name", name);
        root.put("startedAt", startedAt.toString());

        ObjectNode summary = root.putObject("summary");
        summary.put("cases", cases.size());
        summary.put("failed", failedCount());
        ObjectNode means = summary.putObject("means");
        means().forEach(means::put);

        ArrayNode rows = root.putArray("cases");
        for (CaseResult c : cases) {
            ObjectNode row = rows.addObject();
            row.put("id", c.id());
            row.set("output", toJson(c.output()));
            ArrayNode scores = row.putArray("scores");
            for (ScoreEntry entry : c.scores()) {
                ObjectNode score = scores.addObject();
                score.put("key", entry.key());
                if (entry.score() instanceof Score.Bool bool) {
                    score.put("score", bool.value());
                } else {
                    score.put("score", entry.score().doubleValue());
                }
                score.put("comment", entry.comment());
                if (entry.usage() != null) {
                    ObjectNode usage = score.putObject("usage");
                    usage.put("inputTokens", entry.usage().inputTokens());
                    usage.put("outputTokens", entry.usage().outputTokens());
                }
            }
            if (c.error() != null) {
                row.put("error", c.error());
            }
            row.put("durationMillis", c.durationMillis());
        }

        try {
            if (destination.getParent() != null) {
                Files.createDirectories(destination.getParent());
            }
            Files.writeString(
                    destination,
                    Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write the experiment result to " + destination, e);
        }
    }

    /**
     * Loads a file written by {@link #writeJson}.
     *
     * @throws UncheckedIOException if the file cannot be read
     * @throws IllegalArgumentException if it is not a result file, or has another schema version
     */
    public static ExperimentResult readJson(Path source) {
        String text;
        try {
            text = Files.readString(source, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the experiment result " + source, e);
        }
        JsonNode root;
        try {
            root = Json.read(text);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(source + " is not valid JSON", e);
        }
        JsonNode schema = root.get("schema");
        if (schema == null || !schema.isIntegralNumber() || schema.asInt() != SCHEMA_VERSION) {
            throw new IllegalArgumentException(source + " has schema " + schema
                    + "; this version of evals4j reads experiment results with schema " + SCHEMA_VERSION);
        }
        try {
            List<CaseResult> cases = new ArrayList<>();
            for (JsonNode row : root.withArray("cases")) {
                List<ScoreEntry> scores = new ArrayList<>();
                for (JsonNode score : row.withArray("scores")) {
                    JsonNode comment = score.get("comment");
                    JsonNode usage = score.get("usage");
                    scores.add(new ScoreEntry(
                            score.get("key").asText(),
                            Score.coerce(Json.MAPPER.convertValue(score.get("score"), Object.class)),
                            comment == null || comment.isNull() ? null : comment.asText(),
                            usage == null || usage.isNull()
                                    ? null
                                    : new JudgeUsage(usage.path("inputTokens").asLong(), usage.path("outputTokens").asLong())));
                }
                JsonNode error = row.get("error");
                cases.add(new CaseResult(
                        row.get("id").asText(),
                        Json.MAPPER.convertValue(row.get("output"), Object.class),
                        scores,
                        error == null || error.isNull() ? null : error.asText(),
                        row.path("durationMillis").asLong(0)));
            }
            return new ExperimentResult(
                    root.get("name").asText(), Instant.parse(root.get("startedAt").asText()), cases);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(source + " is not a readable experiment result", e);
        }
    }

    /** The output as JSON where it serialises, else its string form, so one odd value cannot lose the run. */
    private static JsonNode toJson(Object output) {
        try {
            return Json.MAPPER.valueToTree(output);
        } catch (IllegalArgumentException e) {
            return Json.MAPPER.getNodeFactory().textNode(String.valueOf(output));
        }
    }
}
