package com.dvarahq.oss.evals4j.opentelemetry;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.ScorerOutput;
import com.dvarahq.oss.evals4j.ScorerRunner;
import com.dvarahq.oss.evals4j.TraceContext;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class OpenTelemetryEvalTracerTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN_ID = "00f067aa0ba902b7";

    private InMemoryLogRecordExporter exported;
    private OpenTelemetrySdk sdk;
    private OpenTelemetryEvalTracer tracer;
    private Tracer spans;
    private ExecutorService pool;

    @BeforeEach
    void setUp() {
        exported = InMemoryLogRecordExporter.create();
        sdk = OpenTelemetrySdk.builder()
                // With no span processor the SDK hands out invalid placeholder spans, which would
                // make every span-id assertion here compare zeros with zeros.
                .setTracerProvider(SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(InMemorySpanExporter.create()))
                        .build())
                .setLoggerProvider(SdkLoggerProvider.builder()
                        .addLogRecordProcessor(SimpleLogRecordProcessor.create(exported))
                        .build())
                .build();
        tracer = OpenTelemetryEvalTracer.create(sdk);
        spans = sdk.getTracer("test");
        pool = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
        sdk.close();
    }

    private Evaluator judge(ScorerOutput output) {
        return Evaluator.from("llm_as_correctness_judge", "correctness", request -> output, tracer);
    }

    private LogRecordData onlyEvent() {
        List<LogRecordData> events = exported.getFinishedLogRecordItems();
        assertThat(events).hasSize(1);
        return events.get(0);
    }

    @Test
    void inlineScoringIsRecordedOnTheCurrentSpan() {
        Span call = spans.spanBuilder("chat gpt-5").startSpan();
        try (Scope ignored = call.makeCurrent()) {
            judge(ScorerOutput.of(true, "matches the reference")).evaluate("q", "a");
        } finally {
            call.end();
        }

        assertThat(call.getSpanContext().isValid()).isTrue();
        LogRecordData event = onlyEvent();
        assertThat(event.getEventName()).isEqualTo("gen_ai.evaluation.result");
        assertThat(event.getSeverity()).isEqualTo(Severity.INFO);
        assertThat(event.getSpanContext().getTraceId()).isEqualTo(call.getSpanContext().getTraceId());
        assertThat(event.getSpanContext().getSpanId()).isEqualTo(call.getSpanContext().getSpanId());
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.EVALUATION_NAME)).isEqualTo("correctness");
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.SCORE_VALUE)).isEqualTo(1.0);
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.SCORE_LABEL)).isEqualTo("pass");
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.EXPLANATION)).isEqualTo("matches the reference");
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.LINKED_KEY)).isTrue();
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.RUN_NAME)).isEqualTo("llm_as_correctness_judge");
    }

    @Test
    void theRequestsTraceContextWinsOverTheCurrentSpan() {
        EvalRequest request = EvalRequest.builder()
                .outputs("a")
                .traceContext(TraceContext.of(TRACE_ID, SPAN_ID))
                .build();
        Span unrelated = spans.spanBuilder("scoring job").startSpan();
        try (Scope ignored = unrelated.makeCurrent()) {
            judge(ScorerOutput.of(false)).evaluate(request);
        } finally {
            unrelated.end();
        }

        LogRecordData event = onlyEvent();
        assertThat(event.getSpanContext().getTraceId()).isEqualTo(TRACE_ID);
        assertThat(event.getSpanContext().getSpanId()).isEqualTo(SPAN_ID);
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.SCORE_LABEL)).isEqualTo("fail");
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.LINKED_KEY)).isTrue();
    }

    @Test
    void aCarriedContextLinksScoresComputedOnAnotherThread() throws Exception {
        // As in background scoring: captured inside the call, scored later where no span is current.
        TraceContext captured;
        Span call = spans.spanBuilder("chat gpt-5").startSpan();
        try (Scope ignored = call.makeCurrent()) {
            captured = OpenTelemetryEvalTracer.currentTraceContext();
        } finally {
            call.end();
        }
        EvalRequest request = EvalRequest.builder().outputs("a").traceContext(captured).build();

        pool.submit(() -> judge(ScorerOutput.of(true)).evaluate(request)).get(5, TimeUnit.SECONDS);

        assertThat(onlyEvent().getSpanContext().getSpanId()).isEqualTo(call.getSpanContext().getSpanId());
    }

    @Test
    void anAsyncScoreFinishingOnAnotherThreadStaysOnTheSpanItStartedIn() throws Exception {
        Span call = spans.spanBuilder("chat gpt-5").startSpan();
        CompletableFuture<List<EvaluatorResult>> scored;
        try (Scope ignored = call.makeCurrent()) {
            scored = ScorerRunner.runAsync("judge", "correctness",
                    request -> CompletableFuture.supplyAsync(() -> ScorerOutput.of(true), pool),
                    EvalRequest.ofOutputs("a"), tracer);
        } finally {
            call.end();
        }
        scored.get(5, TimeUnit.SECONDS);

        assertThat(onlyEvent().getSpanContext().getSpanId()).isEqualTo(call.getSpanContext().getSpanId());
    }

    @Test
    void withNoSpanTheEventIsUnlinkedAndCarriesTheResponseIdWhenKnown() {
        EvalRequest request = EvalRequest.builder()
                .outputs("a")
                .traceContext(TraceContext.ofResponseId("chatcmpl-123"))
                .build();

        judge(ScorerOutput.of(true)).evaluate(request);

        LogRecordData event = onlyEvent();
        assertThat(event.getSpanContext().isValid()).isFalse();
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.LINKED_KEY)).isFalse();
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.RESPONSE_ID)).isEqualTo("chatcmpl-123");
    }

    @Test
    void withNothingKnownTheEventIsUnlinkedWithoutAResponseId() {
        judge(ScorerOutput.of(true)).evaluate("q", "a");

        LogRecordData event = onlyEvent();
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.LINKED_KEY)).isFalse();
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.RESPONSE_ID)).isNull();
    }

    @Test
    void aNumericScoreHasAValueAndNoLabel() {
        judge(ScorerOutput.of(0.75)).evaluate("q", "a");

        LogRecordData event = onlyEvent();
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.SCORE_VALUE)).isEqualTo(0.75);
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.SCORE_LABEL)).isNull();
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.EXPLANATION)).isNull();
    }

    @Test
    void recordsTheJudgesTokenUsage() {
        judge(ScorerOutput.of(com.dvarahq.oss.evals4j.result.Score.of(true), "ok",
                Map.of(JudgeUsage.METADATA_KEY, new JudgeUsage(1200, 80))))
                .evaluate("q", "a");

        LogRecordData event = onlyEvent();
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.INPUT_TOKENS)).isEqualTo(1200L);
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.OUTPUT_TOKENS)).isEqualTo(80L);
    }

    @Test
    void aScorerThatThrowsIsRecordedWithItsErrorType() {
        Evaluator failing = Evaluator.from("llm_as_correctness_judge", "correctness", request -> {
            throw new IllegalStateException("judge returned no JSON");
        }, tracer);

        try {
            failing.evaluate("q", "a");
        } catch (IllegalStateException expected) {
            // the evaluation still fails; the event records it
        }

        LogRecordData event = onlyEvent();
        assertThat(event.getSeverity()).isEqualTo(Severity.ERROR);
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.EVALUATION_NAME)).isEqualTo("correctness");
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.ERROR_TYPE))
                .isEqualTo("java.lang.IllegalStateException");
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.EXPLANATION)).isEqualTo("judge returned no JSON");
        assertThat(event.getAttributes().get(OpenTelemetryEvalTracer.SCORE_VALUE)).isNull();
    }

    @Test
    void emitsOneEventPerResultKey() {
        Map<String, ScorerOutput.Single> byKey = new LinkedHashMap<>();
        byKey.put("json_match:name", ScorerOutput.of(true));
        byKey.put("json_match:age", ScorerOutput.of(false));

        Evaluator.from("json_match_evaluator", "json_match", request -> ScorerOutput.keyed(byKey), tracer)
                .evaluateAll(EvalRequest.ofOutputs("{}"));

        assertThat(exported.getFinishedLogRecordItems())
                .extracting(event -> event.getAttributes().get(OpenTelemetryEvalTracer.EVALUATION_NAME))
                .containsExactly("json_match:name", "json_match:age");
    }

    @Test
    void currentTraceContextIsNullOutsideASpan() {
        assertThat(OpenTelemetryEvalTracer.currentTraceContext()).isNull();
    }

    @Test
    void aForeignTokenStillRecordsTheScoreUnlinked() {
        tracer.onFinish("not ours", "judge", List.of(EvaluatorResult.of("k",
                com.dvarahq.oss.evals4j.result.Score.of(true))));

        assertThat(onlyEvent().getAttributes().get(OpenTelemetryEvalTracer.LINKED_KEY)).isFalse();
    }
}
