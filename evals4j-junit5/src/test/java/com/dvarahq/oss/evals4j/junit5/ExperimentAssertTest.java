package com.dvarahq.oss.evals4j.junit5;

import com.dvarahq.oss.evals4j.experiment.ExperimentResult;
import com.dvarahq.oss.evals4j.experiment.ExperimentResult.CaseResult;
import com.dvarahq.oss.evals4j.experiment.ExperimentResult.ScoreEntry;
import com.dvarahq.oss.evals4j.result.Score;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opentest4j.AssertionFailedError;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExperimentAssertTest {

    private static ExperimentResult run(String name, double... scores) {
        CaseResult[] cases = new CaseResult[scores.length];
        for (int i = 0; i < scores.length; i++) {
            cases[i] = new CaseResult("case-" + i, "out",
                    List.of(new ScoreEntry("correctness", Score.of(scores[i]), null)), null, 0);
        }
        return new ExperimentResult(name, Instant.EPOCH, List.of(cases));
    }

    @Test
    void passesWithinTheAllowedDrop() {
        // Mean 0.8 -> 0.75: down 0.05, which a 0.1 tolerance allows.
        assertThatCode(() -> ExperimentAssert.assertNoRegression(
                        run("old", 1.0, 0.6), run("new", 0.9, 0.6), 0.1))
                .doesNotThrowAnyException();
    }

    @Test
    void failsBeyondTheAllowedDropAndNamesTheCasesThatFell() {
        assertThatThrownBy(() -> ExperimentAssert.assertNoRegression(
                        run("old", 1.0, 1.0), run("new", 1.0, 0.0), 0.1))
                .isInstanceOf(AssertionFailedError.class)
                .hasMessageContaining("Experiment \"new\" scored worse than \"old\" by more than 0.1")
                .hasMessageContaining("correctness: 1.000 -> 0.500, down 0.500 over 2 cases")
                .hasMessageContaining("- `case-1` correctness: 1.000 → 0.000");
    }

    @Test
    void anImprovementPasses() {
        assertThatCode(() -> ExperimentAssert.assertNoRegression(run("old", 0.2), run("new", 0.9), 0.0))
                .doesNotThrowAnyException();
    }

    @Test
    void readsTheBaselineFromAFile(@TempDir Path directory) {
        Path baseline = directory.resolve("baseline.json");
        run("old", 1.0, 1.0).writeJson(baseline);

        assertThatThrownBy(() -> ExperimentAssert.assertNoRegression(baseline, run("new", 0.0, 0.0), 0.1))
                .isInstanceOf(AssertionFailedError.class)
                .hasMessageContaining("down 1.000");
    }

    @Test
    void aMissingBaselineFileFailsRatherThanPassing(@TempDir Path directory) {
        // A mistyped path must not switch the check off unnoticed.
        Path absent = directory.resolve("baseline.json");

        assertThatThrownBy(() -> ExperimentAssert.assertNoRegression(absent, run("new", 1.0), 0.1))
                .isInstanceOf(AssertionFailedError.class)
                .hasMessageContaining("No baseline experiment result at " + absent)
                .hasMessageContaining("writeJson");
    }

    @Test
    void rejectsANegativeTolerance() {
        assertThatThrownBy(() -> ExperimentAssert.assertNoRegression(run("old", 1.0), run("new", 1.0), -0.1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
