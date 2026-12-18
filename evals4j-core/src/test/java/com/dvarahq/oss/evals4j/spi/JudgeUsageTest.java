package com.dvarahq.oss.evals4j.spi;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.code.CodeExtractionStrategy;
import com.dvarahq.oss.evals4j.code.CodeLlmAsJudge;
import com.dvarahq.oss.evals4j.code.JavacEvaluator;
import com.dvarahq.oss.evals4j.internal.Json;
import com.dvarahq.oss.evals4j.judge.LlmAsJudge;
import com.dvarahq.oss.evals4j.prompt.Prompts;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.result.Score;
import com.dvarahq.oss.evals4j.testing.FakeJudgeModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JudgeUsageTest {

    private static final String CODE = "public class Hello { }";

    private static JsonNode extracted(String code) {
        ObjectNode response = Json.object();
        response.put("has_code", code != null);
        response.put("code", code == null ? "" : code);
        return response;
    }

    // ------------------------------------------------------------------ the value

    @Test
    void readsMissingOrZeroInputCountsAsUnknown() {
        // Spring AI fills in zeros when the provider is silent; no real call reads no tokens.
        assertThat(JudgeUsage.fromCounts(null, 5)).isNull();
        assertThat(JudgeUsage.fromCounts(0, 0)).isNull();
        assertThat(JudgeUsage.fromCounts(120, null)).isEqualTo(new JudgeUsage(120, 0));
        assertThat(JudgeUsage.fromCounts(120, 30)).isEqualTo(new JudgeUsage(120, 30));
    }

    @Test
    void sumsKnownUsageAndRefusesToGuessAPartialOne() {
        assertThat(JudgeUsage.sum(List.of(new JudgeUsage(10, 2), new JudgeUsage(5, 1))))
                .isEqualTo(new JudgeUsage(15, 3));
        assertThat(JudgeUsage.sum(Arrays.asList(new JudgeUsage(10, 2), null))).isNull();
        assertThat(new JudgeUsage(15, 3).totalTokens()).isEqualTo(18);
    }

    @Test
    void rejectsNegativeCounts() {
        assertThatThrownBy(() -> new JudgeUsage(-1, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void readsUsageBackFromAResult() {
        EvaluatorResult with = new EvaluatorResult(
                "k", Score.of(true), null, Map.of(JudgeUsage.METADATA_KEY, new JudgeUsage(3, 4)), null);

        assertThat(JudgeUsage.of(with)).isEqualTo(new JudgeUsage(3, 4));
        assertThat(JudgeUsage.of(EvaluatorResult.of("k", Score.of(true)))).isNull();
    }

    // ------------------------------------------------------------------ the SPI default

    @Test
    void aJudgeThatOnlyImplementsInvokeStructuredStillWorksAndReportsNoUsage() {
        JudgeModel custom = (messages, schema) -> Json.read("{\"reasoning\": \"ok\", \"score\": true}");

        assertThat(custom.invokeStructuredWithUsage(List.of(), Json.object()).usage()).isNull();
        assertThat(custom.invokeStructuredWithUsageAsync(List.of(), Json.object()).join().usage()).isNull();

        EvaluatorResult result = LlmAsJudge.builder()
                .prompt(Prompts.CONCISENESS_PROMPT).model(custom).build().evaluate("q", "a");
        assertThat(result.passed()).isTrue();
        assertThat(result.metadata()).doesNotContainKey(JudgeUsage.METADATA_KEY);
    }

    // ------------------------------------------------------------------ evaluators

    @Test
    void llmAsJudgeRecordsItsCallsUsage() {
        LlmAsJudge judge = LlmAsJudge.builder()
                .prompt(Prompts.CONCISENESS_PROMPT)
                .model(FakeJudgeModel.scoring(true, "fine").withUsage(120, 30))
                .build();

        assertThat(JudgeUsage.of(judge.evaluate("q", "a"))).isEqualTo(new JudgeUsage(120, 30));
        assertThat(JudgeUsage.of(judge.evaluateAsync(EvalRequest.of("q", "a")).join()))
                .isEqualTo(new JudgeUsage(120, 30));
    }

    @Test
    void codeLlmAsJudgeAddsTheExtractionCallToTheJudgeCall() {
        EvaluatorResult result = CodeLlmAsJudge.builder()
                .model(FakeJudgeModel.scoring(true, "correct").withUsage(100, 20))
                .extractionStrategy(CodeExtractionStrategy.LLM)
                .extractionModel(FakeJudgeModel.returning(extracted(CODE)).withUsage(10, 2))
                .build()
                .evaluate(EvalRequest.of("write a class", "here you go: " + CODE));

        assertThat(JudgeUsage.of(result)).isEqualTo(new JudgeUsage(110, 22));
    }

    @Test
    void codeLlmAsJudgeAsyncAddsTheExtractionCallToo() {
        EvaluatorResult result = CodeLlmAsJudge.builder()
                .model(FakeJudgeModel.scoring(true, "correct").withUsage(100, 20))
                .extractionStrategy(CodeExtractionStrategy.LLM)
                .extractionModel(FakeJudgeModel.returning(extracted(CODE)).withUsage(10, 2))
                .build()
                .evaluateAsync(EvalRequest.of("write a class", CODE))
                .join();

        assertThat(JudgeUsage.of(result)).isEqualTo(new JudgeUsage(110, 22));
    }

    @Test
    void anUnknownExtractionCostMakesTheTotalUnknown() {
        EvaluatorResult result = CodeLlmAsJudge.builder()
                .model(FakeJudgeModel.scoring(true, "correct").withUsage(100, 20))
                .extractionStrategy(CodeExtractionStrategy.LLM)
                .extractionModel(FakeJudgeModel.returning(extracted(CODE)))
                .build()
                .evaluate(EvalRequest.of("write a class", CODE));

        // Reporting the judge's 120 alone would understate the cost while looking complete.
        assertThat(result.metadata()).doesNotContainKey(JudgeUsage.METADATA_KEY);
    }

    @Test
    void aFailedExtractionStillReportsWhatTheExtractionCost() {
        EvaluatorResult result = CodeLlmAsJudge.builder()
                .model(FakeJudgeModel.scoring(true, "never called"))
                .extractionStrategy(CodeExtractionStrategy.LLM)
                .extractionModel(FakeJudgeModel.returning(extracted(null)).withUsage(10, 2))
                .build()
                .evaluate(EvalRequest.of("write a class", "no code"));

        assertThat(result.passed()).isFalse();
        assertThat(JudgeUsage.of(result)).isEqualTo(new JudgeUsage(10, 2));
    }

    @Test
    void codeLlmAsJudgeWithoutAnLlmExtractionReportsTheJudgeAlone() {
        EvaluatorResult result = CodeLlmAsJudge.builder()
                .model(FakeJudgeModel.scoring(true, "correct").withUsage(100, 20))
                .extractionStrategy(CodeExtractionStrategy.MARKDOWN_CODE_BLOCKS)
                .build()
                .evaluate(EvalRequest.of("write a class", "```java\n" + CODE + "\n```"));

        assertThat(JudgeUsage.of(result)).isEqualTo(new JudgeUsage(100, 20));
    }

    @Test
    void aCodeCheckerReportsItsLlmExtractionCost() {
        EvaluatorResult result = JavacEvaluator.builder()
                .extractionStrategy(CodeExtractionStrategy.LLM)
                .extractionModel(FakeJudgeModel.returning(extracted(CODE)).withUsage(10, 2))
                .build()
                .evaluate(EvalRequest.ofOutputs("somewhere in here there is a class"));

        assertThat(result.passed()).isTrue();
        assertThat(JudgeUsage.of(result)).isEqualTo(new JudgeUsage(10, 2));
    }
}
