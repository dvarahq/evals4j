package com.dvarahq.oss.evals4j.experiment;

import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.experiment.ExperimentResult.CaseResult;
import com.dvarahq.oss.evals4j.experiment.ExperimentResult.ScoreEntry;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.result.Score;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.IntPredicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class JudgeCalibrationTest {

    private static final String KEY = "correctness";

    private static CaseResult scored(String id, Score score) {
        return new CaseResult(id, "answer", List.of(new ScoreEntry(KEY, score, "because " + id)), null, 1);
    }

    private static CaseResult failedCase(String id) {
        return new CaseResult(id, "answer", List.of(), "IllegalStateException: judge timed out", 1);
    }

    private static ExperimentResult result(List<CaseResult> cases) {
        return new ExperimentResult("run", Instant.EPOCH, cases);
    }

    /** 200 cases; humans fail the first 10. */
    private static Dataset twoHundredCases() {
        List<DatasetCase> cases = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            cases.add(DatasetCase.of("c" + i, "q").withLabel(KEY, i >= 10));
        }
        return Dataset.of(cases);
    }

    /** A judge over those 200 that fails the cases {@code fails} picks out. */
    private static List<CaseResult> judgeFailing(IntPredicate fails) {
        List<CaseResult> cases = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            cases.add(scored("c" + i, Score.of(!fails.test(i))));
        }
        return cases;
    }

    // ---- Acceptance: same pass rate, different agreement -----------------------------------

    @Test
    void aJudgeThatFailsWhatHumansFailAgreesFully() {
        JudgeCalibration report = JudgeCalibration.of(twoHundredCases(), result(judgeFailing(i -> i < 10)), KEY);

        assertThat(report.binary()).isTrue();
        assertThat(report.compared()).isEqualTo(200);
        assertThat(report.agreement().getAsDouble()).isEqualTo(1.0);
        assertThat(report.kappa().getAsDouble()).isCloseTo(1.0, within(1e-9));
        assertThat(report.disagreements()).isEmpty();
        assertThat(report.confusion()).isEqualTo(new JudgeCalibration.Confusion(190, 10, 0, 0));
    }

    @Test
    void aJudgeWithTheSamePassRateFailingOtherCasesScoresBelowChance() {
        JudgeCalibration report =
                JudgeCalibration.of(twoHundredCases(), result(judgeFailing(i -> i >= 10 && i < 20)), KEY);

        assertThat(report.agreement().getAsDouble()).isCloseTo(0.9, within(1e-9));
        // po = 0.9, pe = 0.95² + 0.05² = 0.905, κ = (0.9 − 0.905) / 0.095
        assertThat(report.kappa().getAsDouble()).isCloseTo(-0.0526, within(1e-4));
        assertThat(report.disagreements()).hasSize(20);
        assertThat(report.confusion()).isEqualTo(new JudgeCalibration.Confusion(180, 0, 10, 10));
    }

    // ---- Acceptance: shuffled results ------------------------------------------------------

    @Test
    void matchesByCaseIdWhateverTheOrder() {
        List<CaseResult> shuffled = new ArrayList<>(judgeFailing(i -> i < 10));
        Collections.shuffle(shuffled, new Random(18));

        JudgeCalibration report = JudgeCalibration.of(twoHundredCases(), result(shuffled), KEY);

        // A positional join would pair these at random and disagree on most of the 10 failures.
        assertThat(report.kappa().getAsDouble()).isCloseTo(1.0, within(1e-9));
        assertThat(report.disagreements()).isEmpty();
    }

    // ---- Acceptance: errors apart from verdicts ---------------------------------------------

    @Test
    void countsAJudgeThatThrowsAsAnErrorNotAFail() {
        Dataset dataset = Dataset.of(
                DatasetCase.of("ok-1", "q").withLabel(KEY, true),
                DatasetCase.of("ok-2", "q").withLabel(KEY, false),
                DatasetCase.of("boom", "q").withLabel(KEY, true));
        List<CaseResult> cases = List.of(
                scored("ok-1", Score.of(true)), scored("ok-2", Score.of(false)), failedCase("boom"));

        JudgeCalibration report = JudgeCalibration.of(dataset, result(cases), KEY);

        assertThat(report.errors()).containsExactly("boom");
        assertThat(report.compared()).isEqualTo(2);
        assertThat(report.agreement().getAsDouble()).isEqualTo(1.0);
        assertThat(report.disagreements()).isEmpty();
    }

    @Test
    void runJudgesTheStoredAnswerAndCountsItsErrors() {
        List<DatasetCase> cases = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Map<String, Object> metadata = Map.of(JudgeCalibration.OUTPUTS, i < 2 ? "timeout" : "answer " + i);
            cases.add(new DatasetCase("c" + i, "q", null, null, metadata, Map.of(KEY, Score.of(i % 2 == 0))));
        }
        Evaluator judge = request -> {
            if ("timeout".equals(request.outputs())) {
                throw new IllegalStateException("judge timed out");
            }
            // Passes the even-numbered answers, as the humans did.
            int n = Integer.parseInt(request.outputs().toString().substring("answer ".length()));
            return List.of(EvaluatorResult.of(KEY, Score.of(n % 2 == 0)));
        };

        JudgeCalibration report = JudgeCalibration.run(Dataset.of(cases), judge, KEY);

        assertThat(report.errors()).containsExactlyInAnyOrder("c0", "c1");
        assertThat(report.compared()).isEqualTo(4);
        assertThat(report.kappa().getAsDouble()).isCloseTo(1.0, within(1e-9));
    }

    @Test
    void runNeedsTheAnswerEachLabelDescribes() {
        Dataset dataset = Dataset.of(DatasetCase.of("a", "q").withLabel(KEY, true));
        Evaluator judge = request -> List.of(EvaluatorResult.of(KEY, Score.of(true)));

        assertThatThrownBy(() -> JudgeCalibration.run(dataset, judge, KEY))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Case \"a\" is labelled for \"correctness\" but has no \"outputs\" field:"
                        + " the answer the label describes");
    }

    // ---- Which cases count ------------------------------------------------------------------

    @Test
    void leavesOutAndCountsCasesWithoutALabelOrAScore() {
        Dataset dataset = Dataset.of(
                DatasetCase.of("labelled", "q").withLabel(KEY, true),
                DatasetCase.of("other-key", "q").withLabel("helpfulness", true),
                DatasetCase.of("no-labels", "q"),
                DatasetCase.of("not-run", "q").withLabel(KEY, false));
        List<CaseResult> cases = List.of(
                scored("labelled", Score.of(true)),
                scored("other-key", Score.of(false)),
                scored("not-in-dataset", Score.of(false)));

        JudgeCalibration report = JudgeCalibration.of(dataset, result(cases), KEY);

        assertThat(report.compared()).isEqualTo(1);
        assertThat(report.unlabelled()).isEqualTo(2);
        assertThat(report.unscored()).containsExactly("not-run");
        assertThat(report.errors()).isEmpty();
    }

    @Test
    void rejectsAResultWithTheSameCaseTwice() {
        Dataset dataset = Dataset.of(DatasetCase.of("a", "q").withLabel(KEY, true));
        List<CaseResult> twice = List.of(scored("a", Score.of(true)), scored("a", Score.of(false)));

        assertThatThrownBy(() -> JudgeCalibration.of(dataset, result(twice), KEY))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The result has case \"a\" more than once");
    }

    // ---- Undefined statistics ---------------------------------------------------------------

    @Test
    void kappaIsUndefinedWhenEveryoneGivesTheSameVerdict() {
        Dataset dataset = Dataset.of(
                DatasetCase.of("a", "q").withLabel(KEY, true), DatasetCase.of("b", "q").withLabel(KEY, true));
        List<CaseResult> cases = List.of(scored("a", Score.of(true)), scored("b", Score.of(true)));

        JudgeCalibration report = JudgeCalibration.of(dataset, result(cases), KEY);

        assertThat(report.agreement().getAsDouble()).isEqualTo(1.0);
        assertThat(report.kappa()).isEmpty();
        assertThat(report.toMarkdown()).contains("| Cohen's kappa | undefined |");
    }

    @Test
    void nothingIsDefinedWithNoCasesCompared() {
        JudgeCalibration report = JudgeCalibration.of(
                Dataset.of(DatasetCase.of("a", "q")), result(List.of()), KEY);

        assertThat(report.compared()).isZero();
        assertThat(report.agreement()).isEmpty();
        assertThat(report.kappa()).isEmpty();
        assertThat(report.toMarkdown()).contains("| agreement | undefined |");
    }

    // ---- Numeric scores ---------------------------------------------------------------------

    private static JudgeCalibration numeric(double[] human, double[] judge) {
        List<DatasetCase> cases = new ArrayList<>();
        List<CaseResult> results = new ArrayList<>();
        for (int i = 0; i < human.length; i++) {
            cases.add(DatasetCase.of("c" + i, "q").withLabel(KEY, human[i]));
            results.add(scored("c" + i, Score.of(judge[i])));
        }
        return JudgeCalibration.of(Dataset.of(cases), result(results), KEY);
    }

    @Test
    void ranksNumericScoresWithSpearmanAndPearsonAlongside() {
        // Same order, uneven spacing: perfect rank agreement, imperfect linear agreement.
        JudgeCalibration report = numeric(new double[] {1, 2, 3, 4, 5}, new double[] {1, 2, 3, 4, 50});

        assertThat(report.binary()).isFalse();
        assertThat(report.spearman().getAsDouble()).isCloseTo(1.0, within(1e-9));
        assertThat(report.pearson().getAsDouble()).isLessThan(0.9);
        assertThat(report.kappa()).isEmpty();
        assertThat(report.confusion()).isNull();
    }

    @Test
    void averagesTiedRanks() {
        // Human ranks 1.5, 1.5, 3, 4; judge ranks 1, 2, 3.5, 3.5. Pearson on those is 8/9.
        JudgeCalibration report = numeric(new double[] {1, 1, 3, 4}, new double[] {1, 2, 4, 4});

        assertThat(report.spearman().getAsDouble()).isCloseTo(8.0 / 9.0, within(1e-9));
    }

    @Test
    void correlationIsUndefinedWithoutVariance() {
        JudgeCalibration report = numeric(new double[] {3, 3, 3}, new double[] {1, 4, 5});

        assertThat(report.spearman()).isEmpty();
        assertThat(report.pearson()).isEmpty();
        assertThat(report.toMarkdown()).contains("| Spearman | undefined |");
    }

    @Test
    void listsNumericDisagreementsWidestFirst() {
        JudgeCalibration report = numeric(new double[] {5, 3, 1}, new double[] {4, 3, 5});

        assertThat(report.disagreements())
                .extracting(JudgeCalibration.Disagreement::id)
                .containsExactly("c2", "c0");
    }

    @Test
    void aVerdictAgainstANumericScoreIsComparedAsNumbers() {
        Dataset dataset = Dataset.of(
                DatasetCase.of("a", "q").withLabel(KEY, true), DatasetCase.of("b", "q").withLabel(KEY, false));
        List<CaseResult> cases = List.of(scored("a", Score.of(0.9)), scored("b", Score.of(0.2)));

        JudgeCalibration report = JudgeCalibration.of(dataset, result(cases), KEY);

        assertThat(report.binary()).isFalse();
        assertThat(report.spearman().getAsDouble()).isCloseTo(1.0, within(1e-9));
    }

    // ---- Report ------------------------------------------------------------------------------

    @Test
    void printsTheBreakdownAndTheCasesToRead() {
        Dataset dataset = Dataset.of(
                DatasetCase.of("a", "q").withLabel(KEY, true),
                DatasetCase.of("b", "q").withLabel(KEY, false),
                DatasetCase.of("c", "q").withLabel(KEY, false));
        List<CaseResult> cases = List.of(
                scored("a", Score.of(true)),
                new CaseResult("b", "x", List.of(new ScoreEntry(KEY, Score.of(true), "fine | mostly\nyes")), null, 1),
                failedCase("c"));

        String md = JudgeCalibration.of(dataset, result(cases), KEY).toMarkdown();

        assertThat(md)
                .contains("## Judge calibration: correctness")
                .contains("| agreement | 50.0% |")
                .contains("| **judge passed** | 1 | 1 |")
                .contains("| b | false | true | fine \\| mostly yes |")
                .contains("Judge errors, not counted: c");
    }
}
