package com.dvarahq.oss.evals4j.judge;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.result.Score;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class PanelEvaluatorTest {

    private static final EvalRequest REQUEST = EvalRequest.of("question", "answer");

    private static Evaluator judge(boolean verdict) {
        return request -> List.of(EvaluatorResult.of("correctness", Score.of(verdict)));
    }

    private static Evaluator judge(double score) {
        return request -> List.of(EvaluatorResult.of("correctness", Score.of(score)));
    }

    private static Evaluator judge(boolean verdict, JudgeUsage usage) {
        return request -> List.of(EvaluatorResult.of("correctness", Score.of(verdict))
                .withMetadata(Map.of(JudgeUsage.METADATA_KEY, usage)));
    }

    private static Evaluator failing(String message) {
        return request -> {
            throw new IllegalStateException(message);
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(EvaluatorResult result, String key) {
        return (Map<String, Object>) result.metadata().get(key);
    }

    private static PanelEvaluator panel(Evaluator... judges) {
        PanelEvaluator.Builder builder = PanelEvaluator.builder().feedbackKey("correctness");
        for (Evaluator judge : judges) {
            builder.judge(judge);
        }
        return builder.build();
    }

    @Test
    void passesOnAMajorityVote() {
        EvaluatorResult result = panel(judge(true), judge(false), judge(true)).evaluate(REQUEST);

        assertThat(result.key()).isEqualTo("correctness");
        assertThat(result.score()).isEqualTo(Score.of(true));
        assertThat(result.comment()).isEqualTo("2 of 3 judges passed");
        assertThat(result.metadata())
                .containsEntry(PanelEvaluator.DISAGREEMENT_KEY, true)
                .containsEntry(PanelEvaluator.TIE_KEY, false)
                .doesNotContainKey(PanelEvaluator.FAILED_KEY);
        assertThat(map(result, PanelEvaluator.SCORES_KEY)).containsExactly(
                Map.entry("judge_1", (Object) Score.of(true)),
                Map.entry("judge_2", Score.of(false)),
                Map.entry("judge_3", Score.of(true)));
    }

    @Test
    void failsOnAMajorityAgainst() {
        EvaluatorResult result = panel(judge(false), judge(false), judge(true)).evaluate(REQUEST);

        assertThat(result.score()).isEqualTo(Score.of(false));
        assertThat(result.comment()).isEqualTo("1 of 3 judges passed");
    }

    @Test
    void reportsNoDisagreementWhenUnanimous() {
        EvaluatorResult result = panel(judge(true), judge(true), judge(true)).evaluate(REQUEST);

        assertThat(result.metadata()).containsEntry(PanelEvaluator.DISAGREEMENT_KEY, false);
    }

    @Test
    void aTiedVoteDoesNotPass() {
        EvaluatorResult result = panel(judge(true), judge(false), judge(true), judge(false)).evaluate(REQUEST);

        assertThat(result.score()).isEqualTo(Score.of(false));
        assertThat(result.metadata()).containsEntry(PanelEvaluator.TIE_KEY, true);
        assertThat(result.comment()).isEqualTo("Tied vote: 2 of 4 judges passed; a tie does not pass");
    }

    @Test
    void averagesNumericScores() {
        EvaluatorResult result = panel(judge(0.2), judge(0.6), judge(1.0)).evaluate(REQUEST);

        assertThat(result.score()).isInstanceOf(Score.Numeric.class);
        assertThat(result.score().doubleValue()).isCloseTo(0.6, within(1e-9));
        assertThat(result.comment()).isEqualTo("Mean of 3 judges' scores");
        assertThat(result.metadata())
                .containsEntry(PanelEvaluator.DISAGREEMENT_KEY, true)
                .doesNotContainKey(PanelEvaluator.TIE_KEY);
    }

    @Test
    void decidesFromTheJudgesThatAnswered() {
        EvaluatorResult result = PanelEvaluator.builder()
                .feedbackKey("correctness")
                .judge("gpt", judge(true))
                .judge("claude", failing("rate limited"))
                .judge("gemini", judge(true))
                .build()
                .evaluate(REQUEST);

        assertThat(result.score()).isEqualTo(Score.of(true));
        assertThat(result.comment()).isEqualTo("2 of 2 judges passed; 1 of 3 failed and did not vote");
        assertThat(map(result, PanelEvaluator.SCORES_KEY))
                .containsEntry("claude", null)
                .containsEntry("gpt", Score.of(true));
        assertThat(map(result, PanelEvaluator.FAILED_KEY))
                .containsExactly(Map.entry("claude", (Object) "rate limited"));
    }

    @Test
    void aFailureIsNotAFailVote() {
        // One pass and one error must not read as a tie between a pass and a fail.
        EvaluatorResult result = panel(judge(true), failing("timeout")).evaluate(REQUEST);

        assertThat(result.score()).isEqualTo(Score.of(true));
        assertThat(result.metadata()).containsEntry(PanelEvaluator.TIE_KEY, false);
    }

    @Test
    void throwsWhenFewerThanHalfAnswered() {
        PanelEvaluator panel = panel(judge(true), failing("first"), failing("second"));

        assertThatThrownBy(() -> panel.evaluate(REQUEST))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Panel 'correctness': only 1 of 3 judges answered, and at least 2 must")
                .satisfies(error -> assertThat(error.getSuppressed())
                        .extracting(Throwable::getMessage)
                        .containsExactly("first", "second"));
    }

    @Test
    void sumsUsageWhenEveryJudgeReportsIt() {
        EvaluatorResult result = panel(
                judge(true, new JudgeUsage(100, 10)),
                judge(true, new JudgeUsage(200, 20)),
                judge(false, new JudgeUsage(300, 30)))
                .evaluate(REQUEST);

        assertThat(JudgeUsage.of(result)).isEqualTo(new JudgeUsage(600, 60));
    }

    @Test
    void recordsNoUsageWhenAnyJudgesIsUnknown() {
        EvaluatorResult result = panel(judge(true, new JudgeUsage(100, 10)), judge(true), judge(true))
                .evaluate(REQUEST);

        assertThat(JudgeUsage.of(result)).isNull();
    }

    @Test
    void recordsNoUsageWhenAJudgeFailed() {
        // The failed call may still have spent tokens, so the others' sum would understate the cost.
        EvaluatorResult result = panel(
                judge(true, new JudgeUsage(100, 10)), judge(true, new JudgeUsage(100, 10)), failing("x"))
                .evaluate(REQUEST);

        assertThat(JudgeUsage.of(result)).isNull();
    }

    /** A judge whose async evaluation finishes only when the test says so. */
    private static final class HeldJudge implements Evaluator {
        final CompletableFuture<List<EvaluatorResult>> pending = new CompletableFuture<>();
        volatile boolean started;

        @Override
        public List<EvaluatorResult> evaluateAll(EvalRequest request) {
            throw new AssertionError("the async path must not block on the judge");
        }

        @Override
        public CompletableFuture<List<EvaluatorResult>> evaluateAllAsync(EvalRequest request) {
            started = true;
            return pending;
        }

        void finish(boolean verdict) {
            pending.complete(List.of(EvaluatorResult.of("correctness", Score.of(verdict))));
        }
    }

    @Test
    void asksEveryJudgeAtOnceOnTheAsyncPath() throws Exception {
        List<HeldJudge> judges = new ArrayList<>(List.of(new HeldJudge(), new HeldJudge(), new HeldJudge()));
        CompletableFuture<EvaluatorResult> result = panel(judges.toArray(Evaluator[]::new)).evaluateAsync(REQUEST);

        // All three are in flight before any has answered.
        assertThat(judges).allMatch(judge -> judge.started);
        assertThat(result).isNotDone();

        judges.get(0).finish(true);
        judges.get(1).finish(false);
        judges.get(2).finish(true);

        assertThat(result.get(5, TimeUnit.SECONDS).score()).isEqualTo(Score.of(true));
    }

    @Test
    void anAsyncJudgeFailureOnlyLosesItsVote() throws Exception {
        Evaluator failedFuture = new Evaluator() {
            @Override
            public List<EvaluatorResult> evaluateAll(EvalRequest request) {
                throw new AssertionError("unused");
            }

            @Override
            public CompletableFuture<List<EvaluatorResult>> evaluateAllAsync(EvalRequest request) {
                return CompletableFuture.failedFuture(new IllegalStateException("async boom"));
            }
        };
        Evaluator throwsOnCall = new Evaluator() {
            @Override
            public List<EvaluatorResult> evaluateAll(EvalRequest request) {
                throw new AssertionError("unused");
            }

            @Override
            public CompletableFuture<List<EvaluatorResult>> evaluateAllAsync(EvalRequest request) {
                throw new IllegalStateException("sync boom");
            }
        };

        EvaluatorResult result = panel(judge(true), judge(true), failedFuture, throwsOnCall, judge(false))
                .evaluateAsync(REQUEST)
                .get(5, TimeUnit.SECONDS);

        assertThat(result.score()).isEqualTo(Score.of(true));
        assertThat(map(result, PanelEvaluator.FAILED_KEY)).containsExactly(
                Map.entry("judge_3", (Object) "async boom"),
                Map.entry("judge_4", "sync boom"));
    }

    @Test
    void theAsyncPathThrowsWhenFewerThanHalfAnswered() {
        CompletableFuture<EvaluatorResult> result =
                panel(failing("a"), failing("b"), judge(true)).evaluateAsync(REQUEST);

        assertThatThrownBy(result::join)
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("only 1 of 3 judges answered");
    }

    @Test
    void needsAtLeastTwoJudges() {
        assertThatThrownBy(() -> PanelEvaluator.builder().feedbackKey("k").judge(judge(true)).build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("A panel needs at least two judges, but has 1");
    }

    @Test
    void needsAFeedbackKey() {
        assertThatThrownBy(() -> PanelEvaluator.builder().judge(judge(true)).judge(judge(true)).build())
                .isInstanceOf(NullPointerException.class)
                .hasMessageStartingWith("feedbackKey is required");
    }

    @Test
    void rejectsTwoJudgesWithTheSameName() {
        assertThatThrownBy(() -> PanelEvaluator.builder().judge("gpt", judge(true)).judge("gpt", judge(false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A judge named 'gpt' is already on the panel");
    }
}
