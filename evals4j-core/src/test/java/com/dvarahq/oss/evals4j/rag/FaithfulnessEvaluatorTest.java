package com.dvarahq.oss.evals4j.rag;

import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.internal.Json;
import com.dvarahq.oss.evals4j.prompt.PromptTemplate;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.result.Score;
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

class FaithfulnessEvaluatorTest {

    private static final List<String> PASSAGES = List.of(
            "The Eiffel Tower was completed in 1889.",
            "It is 330 metres tall.");

    private static JsonNode claims(String... claims) {
        ObjectNode response = Json.object();
        ArrayNode list = response.putArray("claims");
        for (String claim : claims) {
            list.add(claim);
        }
        return response;
    }

    /** One verdict: {claim number, verdict, passage}. */
    private static JsonNode verdicts(Object[]... verdicts) {
        ObjectNode response = Json.object();
        ArrayNode list = response.putArray("verdicts");
        for (Object[] verdict : verdicts) {
            list.addObject()
                    .put("claim", (Integer) verdict[0])
                    .put("reasoning", "because")
                    .put("verdict", (String) verdict[1])
                    .put("passage", (Integer) verdict[2]);
        }
        return response;
    }

    private static Object[] v(int claim, String verdict, int passage) {
        return new Object[] {claim, verdict, passage};
    }

    private static EvalRequest request(Object context) {
        return EvalRequest.builder()
                .inputs("When was the Eiffel Tower finished, and how tall is it?")
                .outputs("It was finished in 1889. It is 330 metres tall. It is painted gold.")
                .variable("context", context)
                .build();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> claimsOf(EvaluatorResult result) {
        return (List<Map<String, Object>>) result.metadata().get("claims");
    }

    @Test
    void scoresTheShareOfClaimsTheContextSupports() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("The Eiffel Tower was finished in 1889.",
                        "The Eiffel Tower is 330 metres tall.",
                        "The Eiffel Tower is painted gold."),
                verdicts(v(1, "supported", 1), v(2, "supported", 2), v(3, "not_mentioned", 0)));

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build()
                .evaluate(request(PASSAGES));

        assertThat(result.key()).isEqualTo("faithfulness");
        assertThat(result.score()).isEqualTo(Score.of(2.0 / 3));
        assertThat(result.metadata())
                .containsEntry("claim_count", 3)
                .containsEntry("claims_checked", 3)
                .containsEntry("claims_unchecked", 0)
                .containsEntry("supported", 2)
                .containsEntry("contradicted", 0)
                .containsEntry("not_mentioned", 1)
                .containsEntry("judge_calls", 2);
        assertThat(result.comment())
                .startsWith("2 of 3 claims supported by the context.")
                .contains("\"The Eiffel Tower is painted gold.\" (not mentioned)");
        assertThat(model.callCount()).isEqualTo(2);
    }

    @Test
    void reportsEachClaimWithItsVerdictAndDecidingPassage() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("Finished in 1889.", "330 metres tall."),
                verdicts(v(1, "supported", 1), v(2, "supported", 2)));

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build()
                .evaluate(request(PASSAGES));

        assertThat(claimsOf(result)).hasSize(2);
        assertThat(claimsOf(result).get(1))
                .containsEntry("claim", "330 metres tall.")
                .containsEntry("verdict", "supported")
                .containsEntry("passage", 2)
                .containsEntry("reasoning", "because");
        assertThat(result.score()).isEqualTo(Score.of(1.0));
    }

    @Test
    void countsAContradictionAsUnsupportedAndSeparately() {
        // BR-001: a contradiction costs the same as an unmentioned claim, but a test can see it.
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("Finished in 1889.", "Finished in 1901."),
                verdicts(v(1, "supported", 1), v(2, "contradicted", 1)));

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build()
                .evaluate(request(PASSAGES));

        assertThat(result.score()).isEqualTo(Score.of(0.5));
        assertThat(result.metadata())
                .containsEntry("contradicted", 1)
                .containsEntry("not_mentioned", 0);
        assertThat(result.comment()).contains("\"Finished in 1901.\" (contradicted by passage 1)");
    }

    @Test
    void anAnswerWithNoClaimsScoresOneAfterASingleCall() {
        FakeJudgeModel model = FakeJudgeModel.returning(claims());

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build()
                .evaluate(request(PASSAGES));

        assertThat(result.score()).isEqualTo(Score.of(1.0));
        assertThat(result.metadata())
                .containsEntry("no_claims", true)
                .containsEntry("claim_count", 0)
                .containsEntry("judge_calls", 1);
        assertThat(model.callCount()).isEqualTo(1);
    }

    @Test
    void checksOnlyTheFirstMaxClaimsAndSaysTheRestWereNotChecked() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("a", "b", "c", "d"),
                verdicts(v(1, "supported", 1), v(2, "not_mentioned", 0)));

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).maxClaims(2).build()
                .evaluate(request(PASSAGES));

        // Scored on the checked claims only: the unchecked ones are unknown, not unsupported.
        assertThat(result.score()).isEqualTo(Score.of(0.5));
        assertThat(result.metadata())
                .containsEntry("claim_count", 4)
                .containsEntry("claims_checked", 2)
                .containsEntry("claims_unchecked", 2);
        assertThat(result.comment()).contains("2 claims beyond maxClaims (2) not checked.");
        assertThat(model.lastPromptText()).contains("[2] b").doesNotContain("[3] c");
    }

    @Test
    void numbersPassagesAndClaimsInTheVerdictPrompt() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("Finished in 1889."), verdicts(v(1, "supported", 1)));

        FaithfulnessEvaluator.builder().model(model).build().evaluate(request(PASSAGES));

        assertThat(model.lastPromptText())
                .contains("[1] The Eiffel Tower was completed in 1889.\n\n[2] It is 330 metres tall.")
                .contains("[1] Finished in 1889.");
        assertThat(model.lastSchema().path("properties").path("verdicts").path("items")
                        .path("properties").path("verdict").path("enum"))
                .extracting(JsonNode::asText)
                .containsExactly("supported", "contradicted", "not_mentioned");
    }

    @Test
    void treatsAPlainStringContextAsOnePassage() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("Finished in 1889."), verdicts(v(1, "supported", 1)));

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build()
                .evaluate(request("The Eiffel Tower was completed in 1889."));

        assertThat(result.score()).isEqualTo(Score.of(1.0));
        assertThat(model.lastPromptText()).contains("[1] The Eiffel Tower was completed in 1889.")
                .doesNotContain("[2]");
    }

    @Test
    void withNoPassagesEveryClaimIsUnmentionedWithoutASecondCall() {
        FakeJudgeModel model = FakeJudgeModel.returning(claims("Finished in 1889."));

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build()
                .evaluate(request(List.of("", "  ")));

        assertThat(result.score()).isEqualTo(Score.of(0.0));
        assertThat(result.metadata())
                .containsEntry("not_mentioned", 1)
                .containsEntry("judge_calls", 1);
        assertThat(model.callCount()).isEqualTo(1);
    }

    @Test
    void readsVerdictsByClaimNumberNotPosition() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("first", "second"),
                verdicts(v(2, "contradicted", 2), v(1, "supported", 1)));

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build()
                .evaluate(request(PASSAGES));

        assertThat(claimsOf(result).get(0)).containsEntry("claim", "first").containsEntry("verdict", "supported");
        assertThat(claimsOf(result).get(1)).containsEntry("claim", "second").containsEntry("verdict", "contradicted");
    }

    @Test
    void recordsAnOutOfRangeOrIrrelevantPassageAsUnknown() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("first", "second"),
                verdicts(v(1, "supported", 9), v(2, "not_mentioned", 1)));

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build()
                .evaluate(request(PASSAGES));

        assertThat(claimsOf(result).get(0)).containsEntry("passage", null);
        assertThat(claimsOf(result).get(1)).containsEntry("passage", null);
        // A citation slip does not change the verdict.
        assertThat(result.score()).isEqualTo(Score.of(0.5));
    }

    @Test
    void failsWhenTheJudgeSkipsAClaim() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("first", "second"), verdicts(v(1, "supported", 1)));

        assertThatThrownBy(() -> FaithfulnessEvaluator.builder().model(model).build()
                        .evaluate(request(PASSAGES)))
                .isInstanceOf(JudgeModel.JudgeInvocationException.class)
                .hasMessageContaining("no verdict for claim 2 of 2");
    }

    @Test
    void failsOnAnUnknownVerdict() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("first"), verdicts(v(1, "partly", 1)));

        assertThatThrownBy(() -> FaithfulnessEvaluator.builder().model(model).build()
                        .evaluate(request(PASSAGES)))
                .isInstanceOf(JudgeModel.JudgeInvocationException.class)
                .hasMessageContaining("\"partly\"");
    }

    @Test
    void requiresAContextVariableBeforeCallingTheJudge() {
        FakeJudgeModel model = FakeJudgeModel.returning(claims("first"));

        assertThatThrownBy(() -> FaithfulnessEvaluator.builder().model(model).build()
                        .evaluate("question", "answer"))
                .isInstanceOf(PromptTemplate.MissingPromptVariableException.class)
                .hasMessageContaining("{context}");
        assertThat(model.callCount()).isZero();
    }

    @Test
    void worksWithoutAQuestion() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("Finished in 1889."), verdicts(v(1, "supported", 1)));

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build()
                .evaluate(EvalRequest.builder()
                        .outputs("It was finished in 1889.")
                        .variable("context", PASSAGES)
                        .build());

        assertThat(result.score()).isEqualTo(Score.of(1.0));
    }

    @Test
    void theAsyncPathScoresTheSame() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("first", "second"),
                verdicts(v(1, "supported", 1), v(2, "contradicted", 2)));

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build()
                .evaluateAsync(request(PASSAGES)).join();

        assertThat(result.score()).isEqualTo(Score.of(0.5));
        assertThat(result.metadata()).containsEntry("contradicted", 1).containsEntry("judge_calls", 2);
    }

    @Test
    void theAsyncPathFailsTheFutureOnABadVerdict() {
        FakeJudgeModel model = FakeJudgeModel.returning(claims("first"), verdicts());

        assertThatThrownBy(() -> FaithfulnessEvaluator.builder().model(model).build()
                        .evaluateAsync(request(PASSAGES)).join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(JudgeModel.JudgeInvocationException.class);
    }

    @Test
    void honoursACustomFeedbackKey() {
        FakeJudgeModel model = FakeJudgeModel.returning(claims());

        EvaluatorResult result = FaithfulnessEvaluator.builder()
                .model(model).feedbackKey("rag_faithfulness").build()
                .evaluate(request(PASSAGES));

        assertThat(result.key()).isEqualTo("rag_faithfulness");
    }

    @Test
    void rejectsAMaxClaimsBelowOne() {
        assertThatThrownBy(() -> FaithfulnessEvaluator.builder().maxClaims(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxClaims");
    }

    @Test
    void itsPromptsUseOnlyTheVariablesItSupplies() {
        // These are evals4j's own prompts, outside the upstream catalog and its checksums; this is
        // what stops a placeholder edit from failing only at evaluation time.
        assertThat(PromptTemplate.variablesOf(ClaimCheck.CLAIMS_PROMPT))
                .containsExactlyInAnyOrder("inputs", "outputs");
        assertThat(PromptTemplate.variablesOf(ClaimCheck.VERDICTS_PROMPT))
                .containsExactlyInAnyOrder("context", "claims");
    }

    // ------------------------------------------------------------------ token usage

    @Test
    void recordsBothJudgeCallsUsage() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                        claims("Finished in 1889."), verdicts(v(1, "supported", 1)))
                .withUsage(100, 20);

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build().evaluate(request(PASSAGES));

        assertThat(JudgeUsage.of(result)).isEqualTo(new JudgeUsage(200, 40));
    }

    @Test
    void recordsBothJudgeCallsUsageOnTheAsyncPath() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                        claims("Finished in 1889."), verdicts(v(1, "supported", 1)))
                .withUsage(100, 20);

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build()
                .evaluateAsync(request(PASSAGES)).join();

        assertThat(JudgeUsage.of(result)).isEqualTo(new JudgeUsage(200, 40));
    }

    @Test
    void anAnswerWithNoClaimsRecordsTheOneCallItMade() {
        FakeJudgeModel model = FakeJudgeModel.returning(claims()).withUsage(100, 20);

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build().evaluate(request(PASSAGES));

        assertThat(JudgeUsage.of(result)).isEqualTo(new JudgeUsage(100, 20));
    }

    @Test
    void recordsNoUsageWhenTheJudgeReportsNone() {
        FakeJudgeModel model = FakeJudgeModel.returning(
                claims("Finished in 1889."), verdicts(v(1, "supported", 1)));

        EvaluatorResult result = FaithfulnessEvaluator.builder().model(model).build().evaluate(request(PASSAGES));

        assertThat(result.metadata()).doesNotContainKey(JudgeUsage.METADATA_KEY);
    }
}
