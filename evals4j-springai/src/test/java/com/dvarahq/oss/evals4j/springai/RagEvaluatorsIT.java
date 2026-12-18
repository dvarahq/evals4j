package com.dvarahq.oss.evals4j.springai;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.rag.ContextPrecisionEvaluator;
import com.dvarahq.oss.evals4j.rag.ContextRecallEvaluator;
import com.dvarahq.oss.evals4j.rag.FaithfulnessEvaluator;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.spi.JudgeModel;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end checks of the RAG evaluators against a real model. Their prompts are evals4j's own,
 * not upstream's, so a real model is the only check that they read the way they were meant to.
 *
 * <p>Run with {@code ./mvnw -Pit verify} and {@code OPENAI_API_KEY} set. As in
 * {@link SpringAiJudgeModelIT}, the cases are clear-cut and the assertions loose: a judge is not
 * deterministic, so these check direction, not exact scores.
 */
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
class RagEvaluatorsIT {

    private static final String MODEL = System.getenv().getOrDefault("EVALS4J_IT_MODEL", "gpt-5.4");

    private static final String QUESTION = "When was the Eiffel Tower finished, and how tall is it?";
    private static final String COMPLETED = "The Eiffel Tower was completed in 1889.";
    private static final String HEIGHT = "The Eiffel Tower is 330 metres tall.";
    private static final String UNRELATED = "Paris has more than twenty arrondissements' worth of bakeries.";

    private static JudgeModel judge;

    @BeforeAll
    static void setUp() {
        OpenAIClient client = new OpenAIClientImpl(ClientOptions.builder()
                .apiKey(System.getenv("OPENAI_API_KEY"))
                .httpClient(SpringAiOpenAiHttpClient.builder().build())
                .build());

        judge = SpringAiJudgeModel.of(OpenAiChatModel.builder()
                .openAiClient(client)
                .options(OpenAiChatOptions.builder().model(MODEL).build())
                .build());
    }

    private static EvalRequest request(String answer, String reference, List<String> passages) {
        return EvalRequest.builder()
                .inputs(QUESTION)
                .outputs(answer)
                .referenceOutputs(reference)
                .variable("context", passages)
                .build();
    }

    @Test
    void faithfulnessScoresAFullySupportedAnswerAtOne() {
        EvaluatorResult result = FaithfulnessEvaluator.builder().model(judge).build()
                .evaluate(request("It was finished in 1889 and is 330 metres tall.", null,
                        List.of(COMPLETED, HEIGHT)));

        assertThat(result.score().doubleValue()).isEqualTo(1.0);
        assertThat(result.metadata()).containsEntry("judge_calls", 2);
        // The real provider's usage comes through both calls.
        assertThat(JudgeUsage.of(result)).isNotNull();
    }

    @Test
    void faithfulnessCatchesAClaimTheContextDoesNotSupport() {
        EvaluatorResult result = FaithfulnessEvaluator.builder().model(judge).build()
                .evaluateAsync(request(
                        "It was finished in 1889, is 330 metres tall, and is painted gold.", null,
                        List.of(COMPLETED, HEIGHT)))
                .join();

        assertThat(result.score().doubleValue()).isLessThan(1.0);
        assertThat((Integer) result.metadata().get("supported")).isGreaterThanOrEqualTo(2);
        assertThat(result.comment()).containsIgnoringCase("gold");
    }

    @Test
    void contextPrecisionRewardsRankingTheUsefulPassageFirst() {
        ContextPrecisionEvaluator precision = ContextPrecisionEvaluator.builder().model(judge).build();

        double usefulFirst = precision.evaluate(request(null, null, List.of(COMPLETED, UNRELATED)))
                .score().doubleValue();
        double usefulLast = precision.evaluate(request(null, null, List.of(UNRELATED, COMPLETED)))
                .score().doubleValue();

        assertThat(usefulFirst).isEqualTo(1.0);
        assertThat(usefulLast).isLessThan(usefulFirst);
    }

    @Test
    void contextRecallScoresPartialCoverageBelowFullCoverage() {
        ContextRecallEvaluator recall = ContextRecallEvaluator.builder().model(judge).build();
        String reference = "It was finished in 1889 and is 330 metres tall.";

        EvaluatorResult full = recall.evaluate(request(null, reference, List.of(COMPLETED, HEIGHT)));
        EvaluatorResult partial = recall.evaluate(request(null, reference, List.of(COMPLETED, UNRELATED)));

        assertThat(full.score().doubleValue()).isEqualTo(1.0);
        assertThat(partial.score().doubleValue()).isLessThan(1.0).isGreaterThan(0.0);
    }
}
