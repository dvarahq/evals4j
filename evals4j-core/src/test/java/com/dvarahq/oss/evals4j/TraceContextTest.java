package com.dvarahq.oss.evals4j;

import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.spi.EvalTracer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TraceContextTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN_ID = "00f067aa0ba902b7";

    @Test
    void carriesASpanAndAResponseId() {
        TraceContext context = TraceContext.of(TRACE_ID, SPAN_ID).withResponseId("chatcmpl-123");

        assertThat(context.hasSpan()).isTrue();
        assertThat(context.responseId()).isEqualTo("chatcmpl-123");
        assertThat(TraceContext.ofResponseId("chatcmpl-123").hasSpan()).isFalse();
    }

    @Test
    void rejectsATraceIdWithoutASpanId() {
        assertThatThrownBy(() -> new TraceContext(TRACE_ID, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("go together");
    }

    @Test
    void rejectsMalformedIds() {
        assertThatThrownBy(() -> TraceContext.of(TRACE_ID.toUpperCase(), SPAN_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32 lowercase hex");
        assertThatThrownBy(() -> TraceContext.of(TRACE_ID, "abc"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("16 lowercase hex");
    }

    @Test
    void survivesRebuildingTheRequest() {
        // Evaluators that rewrite a request before delegating, such as the trajectory judge, use
        // toBuilder; losing the context there would unlink their scores.
        EvalRequest request = EvalRequest.builder()
                .outputs("a")
                .traceContext(TraceContext.of(TRACE_ID, SPAN_ID))
                .build();

        assertThat(request.toBuilder().outputs("b").build().traceContext()).isEqualTo(request.traceContext());
    }

    @Test
    void theFiveArgumentConstructorStillWorksWithNoContext() {
        assertThat(new EvalRequest("q", "a", null, null, null).traceContext()).isNull();
    }

    /** Records which onStart overload ran and what request it saw. */
    private static final class RecordingTracer implements EvalTracer {
        final List<EvalRequest> seen = new ArrayList<>();

        @Override
        public Object onStart(String runName, String feedbackKey, EvalRequest request) {
            seen.add(request);
            return null;
        }
    }

    @Test
    void scorerRunnerHandsTheRequestToTheTracerOnBothPaths() {
        RecordingTracer tracer = new RecordingTracer();
        EvalRequest request = EvalRequest.builder()
                .outputs("a")
                .traceContext(TraceContext.of(TRACE_ID, SPAN_ID))
                .build();

        ScorerRunner.run("judge", "k", r -> ScorerOutput.of(true), request, tracer);
        ScorerRunner.runAsync("judge", "k", r -> CompletableFuture.completedFuture(ScorerOutput.of(true)), request, tracer)
                .join();

        assertThat(tracer.seen).containsExactly(request, request);
    }

    @Test
    void aTracerWithOnlyTheOldOnStartStillGetsCalled() {
        List<String> started = new ArrayList<>();
        EvalTracer legacy = new EvalTracer() {
            @Override
            public Object onStart(String runName, String feedbackKey) {
                started.add(runName + "/" + feedbackKey);
                return "run-7";
            }
        };

        List<EvaluatorResult> results =
                ScorerRunner.run("judge", "k", r -> ScorerOutput.of(true), EvalRequest.ofOutputs("a"), legacy);

        assertThat(started).containsExactly("judge/k");
        assertThat(results.get(0).sourceRunId()).isEqualTo("run-7");
    }
}
