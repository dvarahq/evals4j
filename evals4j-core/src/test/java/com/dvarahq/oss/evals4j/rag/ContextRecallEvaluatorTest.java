package com.dvarahq.oss.evals4j.rag;

import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.internal.Json;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.result.Score;
import com.dvarahq.oss.evals4j.testing.FakeJudgeModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Recall shares its judging with faithfulness, which {@link FaithfulnessEvaluatorTest} covers in
 * depth; these pin what recall does differently — what it reads, and what it demands.
 */
class ContextRecallEvaluatorTest {

    private static JsonNode claims(String... claims) {
        ObjectNode response = Json.object();
        ArrayNode list = response.putArray("claims");
        for (String claim : claims) {
            list.add(claim);
        }
        return response;
    }

    private static JsonNode verdicts(String... verdicts) {
        ObjectNode response = Json.object();
        ArrayNode list = response.putArray("verdicts");
        for (int i = 0; i < verdicts.length; i++) {
            list.addObject().put("claim", i + 1).put("reasoning", "r").put("verdict", verdicts[i]).put("passage", 1);
        }
        return response;
    }

    private static EvalRequest request() {
        return EvalRequest.builder()
                .inputs("When was the Eiffel Tower finished, and how tall is it?")
                .outputs("The system's own answer, which recall must not read.")
                .referenceOutputs("It was finished in 1889 and is 330 metres tall.")
                .variable("context", List.of("The Eiffel Tower was completed in 1889."))
                .build();
    }

    @Test
    void scoresTheShareOfTheReferenceAnswerThePassagesCover() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("Finished in 1889.", "330 metres tall."),
                verdicts("supported", "not_mentioned"));

        EvaluatorResult result = ContextRecallEvaluator.builder().model(model).build().evaluate(request());

        assertThat(result.key()).isEqualTo("context_recall");
        assertThat(result.score()).isEqualTo(Score.of(0.5));
        assertThat(result.metadata())
                .containsEntry("claim_count", 2)
                .containsEntry("supported", 1)
                .containsEntry("not_mentioned", 1)
                .containsEntry("judge_calls", 2);
        assertThat(result.comment()).contains("\"330 metres tall.\" (not mentioned)");
    }

    @Test
    void splitsTheReferenceAnswerNotTheSystemOutput() {
        // No claims ends the evaluation after the split, so the only prompt seen is the split's.
        FakeJudgeModel splitOnly = FakeJudgeModel.returning(claims());

        ContextRecallEvaluator.builder().model(splitOnly).build().evaluate(request());

        assertThat(splitOnly.callCount()).isEqualTo(1);
        assertThat(splitOnly.lastPromptText())
                .contains("It was finished in 1889 and is 330 metres tall.")
                .doesNotContain("recall must not read");
    }

    @Test
    void failsWithoutAReferenceAnswerBeforeCallingTheJudge() {
        // A1: recall is measured against what the answer should contain.
        FakeJudgeModel model = FakeJudgeModel.returning(claims("x"));

        assertThatThrownBy(() -> ContextRecallEvaluator.builder().model(model).build()
                        .evaluate(request().toBuilder().referenceOutputs(null).build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Context recall needs a reference answer")
                .hasMessageContaining("referenceOutputs");
        assertThat(model.callCount()).isZero();
    }

    @Test
    void theAsyncPathAlsoRefusesAMissingReference() {
        FakeJudgeModel model = FakeJudgeModel.returning(claims("x"));

        assertThatThrownBy(() -> ContextRecallEvaluator.builder().model(model).build()
                        .evaluateAsync(request().toBuilder().referenceOutputs(null).build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Context recall needs a reference answer");
        assertThat(model.callCount()).isZero();
    }

    @Test
    void aReferenceWithNoClaimsScoresOne() {
        EvaluatorResult result = ContextRecallEvaluator.builder()
                .model(FakeJudgeModel.returning(claims())).build()
                .evaluate(request());

        assertThat(result.score()).isEqualTo(Score.of(1.0));
        assertThat(result.comment()).isEqualTo("The reference answer makes no claims to check.");
    }

    @Test
    void theAsyncPathScoresTheSame() {
        EvaluatorResult result = ContextRecallEvaluator.builder()
                .model(FakeJudgeModel.returning(claims("a", "b"), verdicts("supported", "contradicted")))
                .build()
                .evaluateAsync(request()).join();

        assertThat(result.score()).isEqualTo(Score.of(0.5));
        assertThat(result.metadata()).containsEntry("contradicted", 1);
    }

    @Test
    void honoursMaxClaims() {
        EvaluatorResult result = ContextRecallEvaluator.builder()
                .model(FakeJudgeModel.returning(claims("a", "b", "c"), verdicts("supported")))
                .maxClaims(1)
                .build()
                .evaluate(request());

        assertThat(result.metadata()).containsEntry("claims_checked", 1).containsEntry("claims_unchecked", 2);
    }

    @Test
    void recordsBothJudgeCallsUsage() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                        claims("Finished in 1889."), verdicts("supported"))
                .withUsage(100, 20);

        EvaluatorResult result = ContextRecallEvaluator.builder().model(model).build().evaluate(request());

        assertThat(JudgeUsage.of(result)).isEqualTo(new JudgeUsage(200, 40));
    }
}
