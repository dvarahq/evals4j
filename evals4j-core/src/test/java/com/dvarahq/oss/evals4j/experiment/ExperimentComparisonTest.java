package com.dvarahq.oss.evals4j.experiment;

import com.dvarahq.oss.evals4j.experiment.ExperimentComparison.CaseChange;
import com.dvarahq.oss.evals4j.experiment.ExperimentResult.CaseResult;
import com.dvarahq.oss.evals4j.experiment.ExperimentResult.ScoreEntry;
import com.dvarahq.oss.evals4j.result.Score;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class ExperimentComparisonTest {

    /** A case scored under "q" only. */
    private static CaseResult scored(String id, double q) {
        return new CaseResult(id, "out", List.of(new ScoreEntry("q", Score.of(q), null)), null, 0);
    }

    private static CaseResult failed(String id) {
        return new CaseResult(id, null, List.of(), "boom", 0);
    }

    private static ExperimentResult run(String name, CaseResult... cases) {
        return new ExperimentResult(name, Instant.EPOCH, List.of(cases));
    }

    @Test
    void listsWhatImprovedAndWhatRegressedBiggestChangeFirst() {
        ExperimentComparison diff = ExperimentComparison.of(
                run("old", scored("a", 0.5), scored("b", 1.0), scored("c", 0.9), scored("d", 0.2)),
                run("new", scored("a", 0.9), scored("b", 0.4), scored("c", 0.8), scored("d", 0.2)));

        assertThat(diff.improved()).extracting(CaseChange::id).containsExactly("a");
        assertThat(diff.regressed()).extracting(CaseChange::id).containsExactly("b", "c");
        assertThat(diff.regressed().get(0).delta()).isCloseTo(-0.6, within(1e-9));
    }

    @Test
    void averagesTheChangeOverTheComparedCasesOnly() {
        // BR-001: "x" is only in the new run and "y" failed; neither may move the average.
        ExperimentComparison diff = ExperimentComparison.of(
                run("old", scored("a", 1.0), scored("b", 0.5), scored("y", 1.0)),
                run("new", scored("a", 0.5), scored("b", 0.5), scored("x", 0.0), failed("y")));

        ExperimentComparison.KeyChange q = diff.key("q");
        assertThat(q.compared()).isEqualTo(2);
        assertThat(q.baselineMean()).isEqualTo(0.75);
        assertThat(q.currentMean()).isEqualTo(0.5);
        assertThat(q.averageChange()).isEqualTo(-0.25);
    }

    @Test
    void listsCasesInOnlyOneRunAndCasesThatFailed() {
        ExperimentComparison diff = ExperimentComparison.of(
                run("old", scored("a", 1.0), scored("gone", 1.0), failed("f1"), scored("f2", 1.0)),
                run("new", scored("a", 1.0), scored("added", 1.0), scored("f1", 1.0), failed("f2")));

        assertThat(diff.onlyInBaseline()).containsExactly("gone");
        assertThat(diff.onlyInCurrent()).containsExactly("added");
        assertThat(diff.failed()).containsExactly("f1", "f2");
    }

    @Test
    void ignoresAScorerTheBaselineDidNotHave() {
        CaseResult withNewScorer = new CaseResult("a", "out", List.of(
                new ScoreEntry("q", Score.of(1.0), null), new ScoreEntry("new_scorer", Score.of(0.0), null)), null, 0);

        ExperimentComparison diff = ExperimentComparison.of(run("old", scored("a", 1.0)), run("new", withNewScorer));

        assertThat(diff.key("new_scorer")).isNull();
        assertThat(diff.regressed()).isEmpty();
    }

    @Test
    void readsBooleanVerdictsAsOneAndZero() {
        CaseResult passed = new CaseResult("a", "x", List.of(new ScoreEntry("q", Score.of(true), null)), null, 0);
        CaseResult flunked = new CaseResult("a", "x", List.of(new ScoreEntry("q", Score.of(false), null)), null, 0);

        ExperimentComparison diff = ExperimentComparison.of(run("old", passed), run("new", flunked));

        assertThat(diff.regressed()).singleElement().satisfies(change -> {
            assertThat(change.before()).isEqualTo(1.0);
            assertThat(change.after()).isEqualTo(0.0);
        });
    }

    @Test
    void rejectsAResultWithADuplicateCaseId() {
        // Dataset forbids this, but a result file can be edited by hand.
        List<CaseResult> twice = new ArrayList<>(List.of(scored("a", 1.0), scored("a", 0.0)));

        assertThatThrownBy(() -> ExperimentComparison.of(
                        new ExperimentResult("old", Instant.EPOCH, twice), run("new", scored("a", 1.0))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("\"a\" more than once");
    }

    @Test
    void summarisesAsMarkdown() {
        String markdown = ExperimentComparison.of(
                        run("old", scored("a", 1.0), scored("gone", 1.0)),
                        run("new", scored("a", 0.5)))
                .toMarkdown();

        assertThat(markdown)
                .startsWith("# new vs. old")
                .contains("| q | 1 | 1.000 | 0.500 | -0.500 |")
                .contains("## Regressed (1)")
                .contains("- `a` q: 1.000 → 0.500")
                .contains("## Only in old (1)")
                .doesNotContain("## Improved");
    }
}
