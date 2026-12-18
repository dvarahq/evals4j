package com.dvarahq.oss.evals4j.experiment;

import com.dvarahq.oss.evals4j.judge.LlmAsJudge;
import com.dvarahq.oss.evals4j.prompt.Prompts;
import com.dvarahq.oss.evals4j.testing.FakeJudgeModel;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import com.dvarahq.oss.evals4j.EvalScope;
import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.ScorerOutput;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.result.Score;
import com.dvarahq.oss.evals4j.spi.EvalTracer;
import com.dvarahq.oss.evals4j.string.ExactMatch;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExperimentTest {

    private static final Dataset CAPITALS = Dataset.of(
            DatasetCase.of("fr", "France", "Paris"),
            DatasetCase.of("jp", "Japan", "Tokyo"),
            DatasetCase.of("it", "Italy", "Rome"));

    private static final Map<Object, String> ANSWERS = Map.of("France", "Paris", "Japan", "Kyoto", "Italy", "Rome");

    private static Experiment.Builder capitals() {
        return Experiment.builder()
                .name("capitals")
                .dataset(CAPITALS)
                .task(c -> ANSWERS.get(c.inputs()))
                .evaluators(ExactMatch.create());
    }

    @Test
    void scoresEveryCaseInDatasetOrder() {
        ExperimentResult result = capitals().build().run();

        assertThat(result.name()).isEqualTo("capitals");
        assertThat(result.cases()).extracting(ExperimentResult.CaseResult::id).containsExactly("fr", "jp", "it");
        assertThat(result.cases().get(1).output()).isEqualTo("Kyoto");
        assertThat(result.cases().get(1).score(ExactMatch.FEEDBACK_KEY).score()).isEqualTo(Score.of(false));
        assertThat(result.means()).containsEntry(ExactMatch.FEEDBACK_KEY, 2.0 / 3);
        assertThat(result.failedCount()).isZero();
    }

    @Test
    void keepsDatasetOrderWhenLaterCasesFinishFirst() {
        // The first cases sleep longest, so with enough threads they finish last.
        List<DatasetCase> cases = IntStream.range(0, 8)
                .mapToObj(i -> DatasetCase.of("case-" + i, 8 - i, 8 - i)).toList();

        ExperimentResult result = Experiment.builder()
                .name("order")
                .dataset(Dataset.of(cases))
                .task(c -> {
                    sleep(10L * (Integer) c.inputs());
                    return c.inputs();
                })
                .evaluators(ExactMatch.create())
                .concurrency(8)
                .build()
                .run();

        assertThat(result.cases()).extracting(ExperimentResult.CaseResult::id)
                .containsExactlyElementsOf(cases.stream().map(DatasetCase::id).toList());
    }

    @Test
    void runsNoMoreCasesAtOnceThanTheConcurrency() {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        List<DatasetCase> cases = IntStream.range(0, 12).mapToObj(i -> DatasetCase.of("c" + i, i, i)).toList();

        Experiment.builder()
                .name("limit")
                .dataset(Dataset.of(cases))
                .task(c -> {
                    peak.accumulateAndGet(running.incrementAndGet(), Math::max);
                    sleep(20);
                    running.decrementAndGet();
                    return c.inputs();
                })
                .evaluators(ExactMatch.create())
                .concurrency(3)
                .build()
                .run();

        assertThat(peak.get()).isBetween(1, 3);
    }

    @Test
    void aFailingTaskRecordsTheErrorAndTheRunContinues() {
        ExperimentResult result = capitals()
                .task(c -> {
                    if (c.id().equals("jp")) {
                        throw new IllegalStateException("upstream timed out");
                    }
                    return ANSWERS.get(c.inputs());
                })
                .build()
                .run();

        ExperimentResult.CaseResult jp = result.cases().get(1);
        assertThat(jp.failed()).isTrue();
        assertThat(jp.error()).isEqualTo("IllegalStateException: upstream timed out");
        assertThat(jp.scores()).isEmpty();
        assertThat(result.failedCount()).isEqualTo(1);
        // The failure is counted, not scored as zero.
        assertThat(result.means()).containsEntry(ExactMatch.FEEDBACK_KEY, 1.0);
    }

    @Test
    void aFailingScorerFailsOnlyItsCaseAndKeepsTheOutput() {
        Evaluator flaky = Evaluator.from("flaky", "flaky", request -> {
            if ("Kyoto".equals(request.outputs())) {
                throw new IllegalArgumentException("judge refused");
            }
            return ScorerOutput.of(true);
        });

        ExperimentResult result = capitals().evaluators(flaky).build().run();

        ExperimentResult.CaseResult jp = result.cases().get(1);
        assertThat(jp.failed()).isTrue();
        assertThat(jp.output()).isEqualTo("Kyoto");
        assertThat(jp.scores()).isEmpty();
        assertThat(result.cases().get(0).scores()).hasSize(2);
    }

    @Test
    void twoScoresUnderOneKeyFailTheCase() {
        ExperimentResult result = capitals().evaluators(ExactMatch.create()).build().run();

        assertThat(result.cases()).allSatisfy(c -> assertThat(c.error())
                .contains("Two scores under the key \"exact_match\""));
    }

    @Test
    void carriesAnOpenEvalScopeOntoTheWorkers() {
        List<EvaluatorResult> seen = Collections.synchronizedList(new ArrayList<>());
        EvalTracer tracer = new EvalTracer() {
            @Override
            public void onFinish(Object token, String runName, List<EvaluatorResult> results) {
                seen.addAll(results);
            }
        };

        // ExactMatch.create() has no tracer of its own, so it reports to whatever scope is open.
        try (EvalScope.Handle ignored = EvalScope.open(tracer)) {
            capitals().concurrency(2).build().run();
        }

        assertThat(seen).hasSize(3);
    }

    @Test
    void recordsHowLongEachCaseTook() {
        ExperimentResult result = capitals()
                .task(c -> {
                    sleep(25);
                    return ANSWERS.get(c.inputs());
                })
                .build()
                .run();

        assertThat(result.cases()).allSatisfy(c -> assertThat(c.durationMillis()).isGreaterThanOrEqualTo(20));
    }

    @Test
    void anEmptyDatasetProducesAnEmptyResult() {
        ExperimentResult result = capitals().dataset(Dataset.of()).build().run();

        assertThat(result.cases()).isEmpty();
        assertThat(result.means()).isEmpty();
    }

    @Test
    void requiresANameADatasetATaskAndAnEvaluator() {
        assertThatThrownBy(() -> capitals().name(null).build()).hasMessageContaining(".name(");
        assertThatThrownBy(() -> capitals().dataset(null).build()).hasMessageContaining(".dataset(");
        assertThatThrownBy(() -> capitals().task(null).build()).hasMessageContaining(".task(");
        assertThatThrownBy(() -> Experiment.builder().name("x").dataset(CAPITALS).task(c -> c).build())
                .hasMessageContaining(".evaluators(");
        assertThatThrownBy(() -> capitals().concurrency(0)).hasMessageContaining("concurrency");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void recordsEachScoresJudgeUsageAndTheRunsTotal() {
        LlmAsJudge judge = LlmAsJudge.builder()
                .prompt(Prompts.CONCISENESS_PROMPT)
                .feedbackKey("conciseness")
                .model(FakeJudgeModel.scoring(true, "fine").withUsage(100, 20))
                .build();

        // capitals() already scores with exact match; this adds the judge beside it.
        ExperimentResult result = capitals().evaluators(judge).build().run();

        ExperimentResult.CaseResult france = result.cases().get(0);
        assertThat(france.score("conciseness").usage()).isEqualTo(new JudgeUsage(100, 20));
        // Exact match calls no judge, so it reports nothing and adds nothing.
        assertThat(france.score("exact_match").usage()).isNull();
        assertThat(result.judgeUsage()).isEqualTo(new JudgeUsage(300, 60));
    }

    @Test
    void aRunWhereNoScorerReportsUsageHasNoTotal() {
        assertThat(capitals().build().run().judgeUsage()).isNull();
    }
}
