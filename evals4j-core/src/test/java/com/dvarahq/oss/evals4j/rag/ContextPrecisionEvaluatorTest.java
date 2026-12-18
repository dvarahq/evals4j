package com.dvarahq.oss.evals4j.rag;

import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.internal.Json;
import com.dvarahq.oss.evals4j.prompt.PromptTemplate;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.spi.JudgeModel;
import com.dvarahq.oss.evals4j.testing.FakeJudgeModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class ContextPrecisionEvaluatorTest {

    private static final List<String> FOUR = List.of("p1", "p2", "p3", "p4");

    /** One verdict per argument, for passages 1, 2, 3, ... in order. */
    private static JsonNode useful(boolean... useful) {
        ObjectNode response = Json.object();
        ArrayNode list = response.putArray("verdicts");
        for (int i = 0; i < useful.length; i++) {
            list.addObject().put("passage", i + 1).put("reasoning", "because").put("useful", useful[i]);
        }
        return response;
    }

    private static EvalRequest request(List<String> passages) {
        return EvalRequest.builder()
                .inputs("When was the Eiffel Tower finished?")
                .variable("context", passages)
                .build();
    }

    private static double score(List<String> passages, JsonNode verdicts) {
        return ContextPrecisionEvaluator.builder().model(FakeJudgeModel.returning(verdicts)).build()
                .evaluate(request(passages)).score().doubleValue();
    }

    @Test
    void scoresAveragePrecisionOverTheUsefulRanks() {
        // Useful at ranks 1 and 3: (1/1 + 2/3) / 2.
        assertThat(score(FOUR, useful(true, false, true, false))).isCloseTo(5.0 / 6, within(1e-9));
    }

    @Test
    void usefulPassagesFirstScoreOneWhateverFollows() {
        assertThat(score(FOUR, useful(true, true, false, false))).isEqualTo(1.0);
    }

    @Test
    void theSamePassagesRankedLaterScoreLower() {
        // BR-001: same two useful passages, at ranks 3 and 4: (1/3 + 2/4) / 2.
        assertThat(score(FOUR, useful(false, false, true, true))).isCloseTo(5.0 / 12, within(1e-9));
    }

    @Test
    void nothingUsefulScoresZero() {
        assertThat(score(FOUR, useful(false, false, false, false))).isEqualTo(0.0);
    }

    @Test
    void reportsEachPassageVerdictAndTheUsefulRanks() {
        FakeJudgeModel model = FakeJudgeModel.returning(useful(false, true, false, true));

        EvaluatorResult result = ContextPrecisionEvaluator.builder().model(model).build()
                .evaluate(request(FOUR));

        assertThat(result.key()).isEqualTo("context_precision");
        assertThat(result.metadata())
                .containsEntry("passage_count", 4)
                .containsEntry("useful", 2)
                .containsEntry("useful_ranks", List.of(2, 4))
                .containsEntry("judge_calls", 1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> passages = (List<Map<String, Object>>) result.metadata().get("passages");
        assertThat(passages.get(1))
                .containsEntry("passage", 2)
                .containsEntry("useful", true)
                .containsEntry("reasoning", "because");
        assertThat(result.comment()).isEqualTo("2 of 4 passages useful, at ranks 2, 4.");
        assertThat(model.callCount()).isEqualTo(1);
    }

    @Test
    void readsVerdictsByPassageNumberNotPosition() {
        ObjectNode response = Json.object();
        ArrayNode list = response.putArray("verdicts");
        list.addObject().put("passage", 2).put("reasoning", "r").put("useful", false);
        list.addObject().put("passage", 1).put("reasoning", "r").put("useful", true);

        assertThat(score(List.of("p1", "p2"), response)).isEqualTo(1.0);
    }

    @Test
    void sendsTheQuestionReferenceAndNumberedPassages() {
        FakeJudgeModel model = FakeJudgeModel.returning(useful(true, false));

        ContextPrecisionEvaluator.builder().model(model).build().evaluate(EvalRequest.builder()
                .inputs("When was it finished?")
                .referenceOutputs("In 1889.")
                .variable("context", List.of("Completed in 1889.", "It is 330 metres tall."))
                .build());

        assertThat(model.lastPromptText())
                .contains("When was it finished?")
                .contains("<reference_answer>\nIn 1889.\n</reference_answer>")
                .contains("[1] Completed in 1889.\n\n[2] It is 330 metres tall.");
    }

    @Test
    void worksWithoutAReferenceAnswer() {
        FakeJudgeModel model = FakeJudgeModel.returning(useful(true));

        ContextPrecisionEvaluator.builder().model(model).build().evaluate(request(List.of("p1")));

        assertThat(model.lastPromptText()).contains("(no reference answer given)");
    }

    @Test
    void nothingRetrievedScoresZeroWithoutCallingTheJudge() {
        FakeJudgeModel model = FakeJudgeModel.returning(useful());

        EvaluatorResult result = ContextPrecisionEvaluator.builder().model(model).build()
                .evaluate(request(List.of()));

        assertThat(result.score().doubleValue()).isEqualTo(0.0);
        assertThat(result.metadata()).containsEntry("no_passages", true).containsEntry("judge_calls", 0);
        assertThat(model.callCount()).isZero();
    }

    @Test
    void requiresTheQuestion() {
        FakeJudgeModel model = FakeJudgeModel.returning(useful(true));

        assertThatThrownBy(() -> ContextPrecisionEvaluator.builder().model(model).build()
                        .evaluate(EvalRequest.builder().variable("context", List.of("p1")).build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("needs the question");
        assertThat(model.callCount()).isZero();
    }

    @Test
    void requiresAContextVariable() {
        assertThatThrownBy(() -> ContextPrecisionEvaluator.builder()
                        .model(FakeJudgeModel.returning(useful(true))).build()
                        .evaluate("question", "answer"))
                .isInstanceOf(PromptTemplate.MissingPromptVariableException.class)
                .hasMessageContaining("{context}");
    }

    @Test
    void failsWhenTheJudgeSkipsAPassage() {
        assertThatThrownBy(() -> score(List.of("p1", "p2"), useful(true)))
                .isInstanceOf(JudgeModel.JudgeInvocationException.class)
                .hasMessageContaining("no verdict for passage 2 of 2");
    }

    @Test
    void failsOnANonBooleanVerdict() {
        ObjectNode response = Json.object();
        response.putArray("verdicts").addObject().put("passage", 1).put("reasoning", "r").put("useful", "yes");

        assertThatThrownBy(() -> score(List.of("p1"), response))
                .isInstanceOf(JudgeModel.JudgeInvocationException.class)
                .hasMessageContaining("no boolean 'useful'");
    }

    @Test
    void theAsyncPathScoresTheSame() {
        EvaluatorResult result = ContextPrecisionEvaluator.builder()
                .model(FakeJudgeModel.returning(useful(true, false, true, false))).build()
                .evaluateAsync(request(FOUR)).join();

        assertThat(result.score().doubleValue()).isCloseTo(5.0 / 6, within(1e-9));
    }

    @Test
    void theAsyncPathFailsTheFutureOnAMissingVerdict() {
        assertThatThrownBy(() -> ContextPrecisionEvaluator.builder()
                        .model(FakeJudgeModel.returning(useful(true))).build()
                        .evaluateAsync(request(List.of("p1", "p2"))).join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(JudgeModel.JudgeInvocationException.class);
    }

    @Test
    void itsPromptUsesOnlyTheVariablesItSupplies() {
        assertThat(PromptTemplate.variablesOf(ContextPrecisionEvaluator.PROMPT))
                .containsExactlyInAnyOrder("inputs", "reference", "context");
    }

    @Test
    void recordsTheJudgeCallsUsage() {
        ContextPrecisionEvaluator evaluator = ContextPrecisionEvaluator.builder()
                .model(FakeJudgeModel.returning(useful(true, false, true, false)).withUsage(100, 20))
                .build();

        assertThat(JudgeUsage.of(evaluator.evaluate(request(FOUR)))).isEqualTo(new JudgeUsage(100, 20));
        assertThat(JudgeUsage.of(evaluator.evaluateAsync(request(FOUR)).join()))
                .isEqualTo(new JudgeUsage(100, 20));
    }

    @Test
    void noPassagesMakesNoCallAndRecordsNoUsage() {
        EvaluatorResult result = ContextPrecisionEvaluator.builder()
                .model(FakeJudgeModel.returning(useful()).withUsage(100, 20))
                .build()
                .evaluate(request(List.of()));

        assertThat(result.metadata()).doesNotContainKey(JudgeUsage.METADATA_KEY);
    }
}
