package com.dvarahq.oss.evals4j.online;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.EvalScope;
import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.ScorerOutput;
import com.dvarahq.oss.evals4j.judge.LlmAsJudge;
import com.dvarahq.oss.evals4j.prompt.Prompts;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.result.Score;
import com.dvarahq.oss.evals4j.spi.EvalTracer;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import com.dvarahq.oss.evals4j.testing.FakeJudgeModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class BackgroundScorerTest {

    private static final Duration FAST = Duration.ofSeconds(1);

    private BackgroundScorer scorer;
    private final List<ScoredCall> delivered = new CopyOnWriteArrayList<>();

    @AfterEach
    void close() {
        if (scorer != null) {
            scorer.close();
        }
    }

    /** A clock the test moves by hand, so budget periods roll without waiting an hour. */
    private static final class ManualClock extends Clock {
        private volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static Evaluator passing() {
        return Evaluator.from("pass", "pass", request -> ScorerOutput.of(Score.of(true), null));
    }

    /** An evaluator that holds every call until the gate opens. */
    private static Evaluator heldBy(CountDownLatch gate) {
        return request -> {
            try {
                gate.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return List.of(EvaluatorResult.of("held", Score.of(true)));
        };
    }

    private static LlmAsJudge judgeCosting(long input, long output) {
        return LlmAsJudge.builder()
                .prompt(Prompts.CONCISENESS_PROMPT)
                .model(FakeJudgeModel.scoring(true, "fine").withUsage(input, output))
                .build();
    }

    private void awaitSettled(long calls) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            BackgroundScorerMetrics m = scorer.metrics();
            if (m.scored() + m.failed() >= calls) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("calls did not settle: " + scorer.metrics());
    }

    private BackgroundScorer.Builder builder() {
        return BackgroundScorer.builder().onResult(delivered::add);
    }

    // ------------------------------------------------------------------ never blocking

    @Test
    void submitReturnsAtOnceWhileTheJudgeIsStillWorking() {
        CountDownLatch gate = new CountDownLatch(1);
        scorer = builder().evaluator(heldBy(gate)).build();

        Submission submission = assertTimeoutPreemptively(FAST, () -> scorer.submit("q", "a"));

        assertThat(submission).isEqualTo(Submission.QUEUED);
        assertThat(delivered).isEmpty();
        gate.countDown();
        awaitSettled(1);
        assertThat(delivered).singleElement().satisfies(call -> {
            assertThat(call.request().inputs()).isEqualTo("q");
            assertThat(call.results()).extracting(EvaluatorResult::key).containsExactly("held");
        });
    }

    @Test
    void aFullQueueDropsTheCallInsteadOfWaiting() {
        CountDownLatch gate = new CountDownLatch(1);
        scorer = builder().evaluator(heldBy(gate)).concurrency(1).queueCapacity(1).build();

        List<Submission> submissions = assertTimeoutPreemptively(FAST, () -> List.of(
                scorer.submit("running", "a"), scorer.submit("waiting", "a"), scorer.submit("dropped", "a")));

        assertThat(submissions).containsExactly(Submission.QUEUED, Submission.QUEUED, Submission.QUEUE_FULL);
        gate.countDown();
        awaitSettled(2);
        BackgroundScorerMetrics m = scorer.metrics();
        assertThat(m.droppedQueueFull()).isEqualTo(1);
        assertThat(m.dropped()).isEqualTo(1);
        assertThat(m.scored()).isEqualTo(2);
        assertThat(delivered).extracting(call -> call.request().inputs()).containsExactly("running", "waiting");
    }

    @Test
    void aClosedRunnerRefusesCallsWithoutBlocking() {
        scorer = builder().evaluator(passing()).build();
        scorer.close();

        assertThat(assertTimeoutPreemptively(FAST, () -> scorer.submit("q", "a"))).isEqualTo(Submission.STOPPED);
        assertThat(scorer.metrics().rejectedStopped()).isEqualTo(1);
    }

    @Test
    void closeLetsQueuedCallsFinish() {
        CountDownLatch gate = new CountDownLatch(1);
        scorer = builder().evaluator(heldBy(gate)).concurrency(1).build();
        scorer.submit("first", "a");
        scorer.submit("second", "a");

        gate.countDown();
        scorer.close();

        assertThat(scorer.metrics().scored()).isEqualTo(2);
        assertThat(delivered).hasSize(2);
    }

    // ------------------------------------------------------------------ sampling

    @Test
    void samplesByTheRate() {
        Deque<Double> draws = new ArrayDeque<>(List.of(0.10, 0.90, 0.24, 0.25));
        scorer = builder().evaluator(passing()).sampleRate(0.25).random(draws::pop).build();

        assertThat(List.of(scorer.submit("1", "a"), scorer.submit("2", "a"),
                        scorer.submit("3", "a"), scorer.submit("4", "a")))
                .containsExactly(Submission.QUEUED, Submission.NOT_SAMPLED, Submission.QUEUED, Submission.NOT_SAMPLED);
        awaitSettled(2);
        BackgroundScorerMetrics m = scorer.metrics();
        assertThat(m.submitted()).isEqualTo(4);
        assertThat(m.sampled()).isEqualTo(2);
        assertThat(m.scored()).isEqualTo(2);
    }

    @Test
    void aZeroRateScoresNothingAndAFullRateNeverDraws() {
        scorer = builder().evaluator(passing()).sampleRate(0.0).build();
        assertThat(scorer.submit("q", "a")).isEqualTo(Submission.NOT_SAMPLED);
        scorer.close();

        scorer = builder().evaluator(passing())
                .random(() -> { throw new AssertionError("a rate of 1 must not draw"); })
                .build();
        assertThat(scorer.submit("q", "a")).isEqualTo(Submission.QUEUED);
    }

    // ------------------------------------------------------------------ budget

    @Test
    void chargesEachCallsUsageAndPausesSamplingOnceTheBudgetIsSpent() {
        ManualClock clock = new ManualClock();
        scorer = builder().evaluator(judgeCosting(60, 40)).concurrency(1)
                .tokenBudgetPerHour(150).clock(clock).build();

        assertThat(scorer.submit("1", "a")).isEqualTo(Submission.QUEUED);
        awaitSettled(1);
        assertThat(scorer.submit("2", "a")).isEqualTo(Submission.QUEUED);   // 100 of 150 spent
        awaitSettled(2);
        assertThat(scorer.submit("3", "a")).isEqualTo(Submission.BUDGET_SPENT);

        BackgroundScorerMetrics m = scorer.metrics();
        assertThat(m.budgetSpent()).isTrue();
        assertThat(m.skippedForBudget()).isEqualTo(1);
        assertThat(m.inputTokens()).isEqualTo(120);
        assertThat(m.outputTokens()).isEqualTo(80);
        assertThat(m.tokensSpent()).isEqualTo(200);
        assertThat(delivered).extracting(ScoredCall::usage).containsOnly(new JudgeUsage(60, 40));
    }

    @Test
    void theBudgetResetsWhenTheNextPeriodStarts() {
        ManualClock clock = new ManualClock();
        scorer = builder().evaluator(judgeCosting(60, 40)).concurrency(1)
                .tokenBudget(100, Duration.ofMinutes(10)).clock(clock).build();

        scorer.submit("1", "a");
        awaitSettled(1);
        assertThat(scorer.submit("2", "a")).isEqualTo(Submission.BUDGET_SPENT);

        clock.advance(Duration.ofMinutes(10));

        assertThat(scorer.metrics().budgetSpent()).isFalse();
        assertThat(scorer.submit("3", "a")).isEqualTo(Submission.QUEUED);
        awaitSettled(2);
        // Lifetime totals keep counting across periods.
        assertThat(scorer.metrics().tokensSpent()).isEqualTo(200);
    }

    @Test
    void countsResultsThatReportNoUsageSoAnUndercountingBudgetIsVisible() {
        LlmAsJudge silent = LlmAsJudge.builder()
                .prompt(Prompts.CONCISENESS_PROMPT)
                .model(FakeJudgeModel.scoring(true, "fine"))
                .build();
        scorer = builder().evaluator(silent).evaluator(judgeCosting(10, 5)).concurrency(1)
                .tokenBudgetPerHour(1_000).build();

        scorer.submit("q", "a");
        awaitSettled(1);

        assertThat(scorer.metrics().resultsWithoutUsage()).isEqualTo(1);
        assertThat(scorer.metrics().tokensSpent()).isEqualTo(15);
        assertThat(delivered.get(0).usage()).isEqualTo(new JudgeUsage(10, 5));
    }

    // ------------------------------------------------------------------ failures

    @Test
    void anEvaluatorThatThrowsFailsTheCallAndStillChargesWhatRan() {
        AtomicReference<Throwable> error = new AtomicReference<>();
        Evaluator broken = request -> { throw new IllegalStateException("judge down"); };
        scorer = builder().evaluator(judgeCosting(10, 5)).evaluator(broken)
                .tokenBudgetPerHour(1_000)
                .onError((request, e) -> error.set(e))
                .build();

        scorer.submit("q", "a");
        awaitSettled(1);

        BackgroundScorerMetrics m = scorer.metrics();
        assertThat(m.failed()).isEqualTo(1);
        assertThat(m.scored()).isZero();
        assertThat(m.tokensSpent()).isEqualTo(15);
        assertThat(error.get()).hasMessage("judge down");
        assertThat(delivered).isEmpty();
    }

    @Test
    void aCallbackThatThrowsIsNotAScoringFailure() {
        scorer = BackgroundScorer.builder().evaluator(passing())
                .onResult(call -> { throw new IllegalStateException("callback bug"); })
                .build();

        scorer.submit("q", "a");
        awaitSettled(1);

        assertThat(scorer.metrics().scored()).isEqualTo(1);
        assertThat(scorer.metrics().failed()).isZero();
    }

    // ------------------------------------------------------------------ scope

    @Test
    void carriesAnOpenEvalScopeOntoTheWorkers() {
        List<String> runs = new CopyOnWriteArrayList<>();
        EvalTracer tracer = new EvalTracer() {
            @Override
            public void onFinish(Object token, String runName, List<EvaluatorResult> results) {
                runs.add(runName);
            }
        };
        scorer = builder().evaluator(passing()).build();

        try (EvalScope.Handle ignored = EvalScope.open(tracer)) {
            scorer.submit("q", "a");
        }
        awaitSettled(1);

        assertThat(runs).containsExactly("pass");
    }

    // ------------------------------------------------------------------ configuration

    @Test
    void rejectsAnIncompleteOrNonsensicalConfiguration() {
        assertThatThrownBy(() -> BackgroundScorer.builder().onResult(c -> {}).build())
                .hasMessageContaining("at least one evaluator");
        assertThatThrownBy(() -> BackgroundScorer.builder().evaluator(passing()).build())
                .hasMessageContaining("onResult");
        assertThatThrownBy(() -> BackgroundScorer.builder().sampleRate(1.5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackgroundScorer.builder().sampleRate(Double.NaN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackgroundScorer.builder().concurrency(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackgroundScorer.builder().queueCapacity(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackgroundScorer.builder().tokenBudget(0, Duration.ofHours(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
