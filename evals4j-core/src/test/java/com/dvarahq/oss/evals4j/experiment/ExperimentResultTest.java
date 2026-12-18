package com.dvarahq.oss.evals4j.experiment;

import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import com.dvarahq.oss.evals4j.experiment.ExperimentResult.CaseResult;
import com.dvarahq.oss.evals4j.experiment.ExperimentResult.ScoreEntry;
import com.dvarahq.oss.evals4j.result.Score;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExperimentResultTest {

    @TempDir
    Path directory;

    private static final Instant STARTED = Instant.parse("2026-12-18T10:00:00Z");

    private static ExperimentResult sample() {
        return new ExperimentResult("v2", STARTED, List.of(
                new CaseResult("a", Map.of("text", "Paris"),
                        List.of(new ScoreEntry("exact_match", Score.of(true), null),
                                new ScoreEntry("faithfulness", Score.of(0.5), "1 of 2 claims supported.")),
                        null, 120),
                new CaseResult("b", null, List.of(), "IllegalStateException: timed out", 30001)));
    }

    @Test
    void roundTripsThroughJson() {
        Path file = directory.resolve("nested/v2.json");
        sample().writeJson(file);

        ExperimentResult read = ExperimentResult.readJson(file);

        assertThat(read.name()).isEqualTo("v2");
        assertThat(read.startedAt()).isEqualTo(STARTED);
        assertThat(read.cases()).hasSize(2);
        CaseResult a = read.cases().get(0);
        assertThat(a.output()).isEqualTo(Map.of("text", "Paris"));
        // A verdict stays a verdict and a measurement a measurement.
        assertThat(a.score("exact_match").score()).isEqualTo(Score.of(true));
        assertThat(a.score("faithfulness").score()).isEqualTo(Score.of(0.5));
        assertThat(a.score("faithfulness").comment()).isEqualTo("1 of 2 claims supported.");
        assertThat(a.durationMillis()).isEqualTo(120);
        CaseResult b = read.cases().get(1);
        assertThat(b.failed()).isTrue();
        assertThat(b.error()).isEqualTo("IllegalStateException: timed out");
    }

    @Test
    void writesTheSchemaVersionAndASummary() throws IOException {
        Path file = directory.resolve("v2.json");
        sample().writeJson(file);

        assertThat(Files.readString(file))
                .contains("\"schema\" : " + ExperimentResult.SCHEMA_VERSION)
                .contains("\"failed\" : 1")
                .contains("\"exact_match\" : 1.0");
    }

    @Test
    void meansLeaveFailedCasesOut() {
        assertThat(sample().means()).containsEntry("exact_match", 1.0).containsEntry("faithfulness", 0.5);
        assertThat(sample().failedCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "0", "\"1\"", "null"})
    void refusesAnotherSchemaVersion(String schema) throws IOException {
        Path file = directory.resolve("v.json");
        Files.writeString(file, "{\"schema\":" + schema + ",\"name\":\"x\",\"startedAt\":\"2026-01-01T00:00:00Z\",\"cases\":[]}");

        assertThatThrownBy(() -> ExperimentResult.readJson(file))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("schema " + ExperimentResult.SCHEMA_VERSION);
    }

    @Test
    void refusesAFileWithNoSchema() throws IOException {
        // Unlike EvalReport's baseline, which predates its check, every result file has one.
        Path file = directory.resolve("v.json");
        Files.writeString(file, "{\"name\":\"x\",\"startedAt\":\"2026-01-01T00:00:00Z\",\"cases\":[]}");

        assertThatThrownBy(() -> ExperimentResult.readJson(file)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesAFileThatIsNotJson() throws IOException {
        Path file = directory.resolve("v.json");
        Files.writeString(file, "not json");

        assertThatThrownBy(() -> ExperimentResult.readJson(file))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not valid JSON");
    }

    @Test
    void refusesAResultFileWithMissingFields() throws IOException {
        Path file = directory.resolve("v.json");
        Files.writeString(file, "{\"schema\":1,\"cases\":[{\"scores\":[]}]}");

        assertThatThrownBy(() -> ExperimentResult.readJson(file))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a readable experiment result");
    }

    @Test
    void aMissingFileIsAnIoError() {
        assertThatThrownBy(() -> ExperimentResult.readJson(directory.resolve("absent.json")))
                .isInstanceOf(UncheckedIOException.class);
    }

    @Test
    void writesAnOutputJacksonCannotSerialiseAsItsString(@TempDir Path dir) {
        Object opaque = new Object() {
            @Override
            public String toString() {
                return "opaque answer";
            }
        };
        Path file = dir.resolve("v.json");
        new ExperimentResult("x", STARTED, List.of(new CaseResult("a", opaque, List.of(), null, 0))).writeJson(file);

        assertThat(ExperimentResult.readJson(file).cases().get(0).output()).isEqualTo("opaque answer");
    }

    @Test
    void roundTripsJudgeUsage() {
        ExperimentResult withUsage = new ExperimentResult("v3", STARTED, List.of(
                new CaseResult("a", "Paris",
                        List.of(new ScoreEntry("conciseness", Score.of(true), "fine", new JudgeUsage(100, 20)),
                                new ScoreEntry("exact_match", Score.of(true), null)),
                        null, 50)));
        Path file = directory.resolve("v3.json");
        withUsage.writeJson(file);

        ExperimentResult read = ExperimentResult.readJson(file);

        assertThat(read.cases().get(0).score("conciseness").usage()).isEqualTo(new JudgeUsage(100, 20));
        assertThat(read.cases().get(0).score("exact_match").usage()).isNull();
        assertThat(read.judgeUsage()).isEqualTo(new JudgeUsage(100, 20));
    }
}
