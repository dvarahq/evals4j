package com.dvarahq.oss.evals4j.opentelemetry;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.TraceContext;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.result.Score;
import com.dvarahq.oss.evals4j.spi.EvalTracer;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.LogRecordBuilder;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;

import java.util.List;
import java.util.Objects;

/**
 * Records each score as an OpenTelemetry GenAI {@code gen_ai.evaluation.result} event on the trace
 * of the call it scored, so any OpenTelemetry back end shows the score beside the call.
 *
 * <pre>{@code
 * EvalTracer tracer = OpenTelemetryEvalTracer.create(openTelemetry);
 * LlmAsJudge judge = LlmAsJudge.builder()...tracer(tracer).build();
 * // or for every evaluator in a block: try (EvalScope.Handle scope = EvalScope.open(tracer)) { ... }
 * }</pre>
 *
 * <p>An event is a log record with an event name, emitted through the OpenTelemetry Logs API. It
 * carries {@code gen_ai.evaluation.name} (the result's key), {@code gen_ai.evaluation.score.value},
 * {@code gen_ai.evaluation.score.label} ({@code pass} or {@code fail}, for pass/fail scores only),
 * {@code gen_ai.evaluation.explanation} (the comment), and {@code error.type} when the scorer threw.
 * Fields the convention has no name for are under {@code evals4j.}: the judge's token usage, the
 * evaluator's run name, and whether the event is linked to the scored call.
 *
 * <p><strong>Which call a score belongs to</strong> is decided when scoring starts, in this order:
 * <ol>
 *   <li>the request's {@link EvalRequest#traceContext() trace context}, when it names a span: what
 *       background scoring and experiments need, since they score on other threads, where the
 *       caller's context is gone. {@link #currentTraceContext()} captures it at the call site;</li>
 *   <li>otherwise the current OpenTelemetry context, which is the scored call's when scoring runs
 *       inline, inside that call's span;</li>
 *   <li>otherwise none: the event has no parent and {@value #LINKED} is {@code false}. If the
 *       request carries the provider's response id, the event has {@code gen_ai.response.id}, which
 *       the convention prescribes for correlating an evaluation when no span is available.</li>
 * </ol>
 *
 * <p><strong>The convention is still in development.</strong> {@code gen_ai.evaluation.result} and
 * its attributes are marked Development in the OpenTelemetry GenAI semantic conventions, and names may
 * change before they are stable. This follows the event as defined in
 * {@code open-telemetry/semantic-conventions-genai} at commit {@value #CONVENTION_COMMIT}
 * (2026-12-18), which no release includes yet.
 *
 * <p>Only {@code opentelemetry-api} is needed. Without an SDK installed, as with the API's no-op
 * default, events go nowhere and cost almost nothing.
 */
public final class OpenTelemetryEvalTracer implements EvalTracer {

    /** The event name the convention requires. */
    public static final String EVENT_NAME = "gen_ai.evaluation.result";

    /** The {@code semantic-conventions-genai} commit whose event definition this follows. */
    public static final String CONVENTION_COMMIT = "10c8055";

    /** The instrumentation scope the events are emitted under. */
    public static final String INSTRUMENTATION_SCOPE = "com.dvarahq.oss.evals4j";

    static final AttributeKey<String> EVALUATION_NAME = AttributeKey.stringKey("gen_ai.evaluation.name");
    static final AttributeKey<Double> SCORE_VALUE = AttributeKey.doubleKey("gen_ai.evaluation.score.value");
    static final AttributeKey<String> SCORE_LABEL = AttributeKey.stringKey("gen_ai.evaluation.score.label");
    static final AttributeKey<String> EXPLANATION = AttributeKey.stringKey("gen_ai.evaluation.explanation");
    static final AttributeKey<String> RESPONSE_ID = AttributeKey.stringKey("gen_ai.response.id");
    static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");

    /** Whether the event is parented to the scored call's span. */
    public static final String LINKED = "evals4j.evaluation.linked";

    static final AttributeKey<Boolean> LINKED_KEY = AttributeKey.booleanKey(LINKED);
    static final AttributeKey<String> RUN_NAME = AttributeKey.stringKey("evals4j.evaluation.run_name");
    static final AttributeKey<Long> INPUT_TOKENS = AttributeKey.longKey("evals4j.judge.input_tokens");
    static final AttributeKey<Long> OUTPUT_TOKENS = AttributeKey.longKey("evals4j.judge.output_tokens");

    private final Logger logger;

    private OpenTelemetryEvalTracer(Logger logger) {
        this.logger = logger;
    }

    /** A tracer emitting through {@code openTelemetry}'s logger provider. */
    public static OpenTelemetryEvalTracer create(OpenTelemetry openTelemetry) {
        Objects.requireNonNull(openTelemetry, "openTelemetry");
        return new OpenTelemetryEvalTracer(openTelemetry.getLogsBridge().get(INSTRUMENTATION_SCOPE));
    }

    /** A tracer emitting through {@link GlobalOpenTelemetry}, for applications that install it there. */
    public static OpenTelemetryEvalTracer create() {
        return create(GlobalOpenTelemetry.get());
    }

    /**
     * The current span as a {@link TraceContext}, or {@code null} when there is none. Call it inside
     * the traced call and put the result on the request, so a score computed later, on another
     * thread, is still recorded against that call:
     *
     * <pre>{@code
     * backgroundScorer.submit(EvalRequest.builder()
     *         .inputs(question).outputs(answer)
     *         .traceContext(OpenTelemetryEvalTracer.currentTraceContext())
     *         .build());
     * }</pre>
     */
    public static TraceContext currentTraceContext() {
        SpanContext span = Span.current().getSpanContext();
        return span.isValid() ? TraceContext.of(span.getTraceId(), span.getSpanId()) : null;
    }

    /** Where a run's events go, decided when it starts. */
    private record Run(String feedbackKey, Context parent, boolean linked, String responseId) {}

    @Override
    public Object onStart(String runName, String feedbackKey) {
        return onStart(runName, feedbackKey, null);
    }

    @Override
    public Object onStart(String runName, String feedbackKey, EvalRequest request) {
        TraceContext carried = request == null ? null : request.traceContext();
        String responseId = carried == null ? null : carried.responseId();
        if (carried != null && carried.hasSpan()) {
            // The carrier keeps no sampling decision. Marked sampled, so a pipeline that drops log
            // records of unsampled traces does not drop scores for a call that was in fact traced.
            SpanContext span = SpanContext.createFromRemoteParent(
                    carried.traceId(), carried.spanId(), TraceFlags.getSampled(), TraceState.getDefault());
            if (span.isValid()) {
                return new Run(feedbackKey, Context.root().with(Span.wrap(span)), true, responseId);
            }
        }
        Context current = Context.current();
        if (Span.fromContext(current).getSpanContext().isValid()) {
            return new Run(feedbackKey, current, true, responseId);
        }
        return new Run(feedbackKey, Context.root(), false, responseId);
    }

    @Override
    public void onFinish(Object token, String runName, List<EvaluatorResult> results) {
        Run run = run(token, runName);
        for (EvaluatorResult result : results) {
            LogRecordBuilder event = event(run, runName, result.key()).setSeverity(Severity.INFO);
            Score score = result.score();
            event.setAttribute(SCORE_VALUE, score.doubleValue());
            if (score instanceof Score.Bool verdict) {
                event.setAttribute(SCORE_LABEL, verdict.value() ? "pass" : "fail");
            }
            if (result.comment() != null) {
                event.setAttribute(EXPLANATION, result.comment());
            }
            JudgeUsage usage = JudgeUsage.of(result);
            if (usage != null) {
                event.setAttribute(INPUT_TOKENS, usage.inputTokens());
                event.setAttribute(OUTPUT_TOKENS, usage.outputTokens());
            }
            event.emit();
        }
    }

    @Override
    public void onError(Object token, String runName, Throwable error) {
        Run run = run(token, runName);
        LogRecordBuilder event = event(run, runName, run.feedbackKey())
                .setSeverity(Severity.ERROR)
                // The convention asks for the exception's canonical name, a low-cardinality identifier.
                .setAttribute(ERROR_TYPE, error.getClass().getName());
        if (error.getMessage() != null) {
            event.setAttribute(EXPLANATION, error.getMessage());
        }
        event.emit();
    }

    private LogRecordBuilder event(Run run, String runName, String evaluationName) {
        LogRecordBuilder event = logger.logRecordBuilder()
                .setEventName(EVENT_NAME)
                .setContext(run.parent())
                .setAttribute(EVALUATION_NAME, evaluationName)
                .setAttribute(LINKED_KEY, run.linked())
                .setAttribute(RUN_NAME, runName);
        if (run.responseId() != null) {
            event.setAttribute(RESPONSE_ID, run.responseId());
        }
        return event;
    }

    /**
     * The run this tracer started. Any other token means a caller skipped {@code onStart}; the score
     * is still recorded, unlinked, because a tracer must never fail the evaluation it observes.
     */
    private static Run run(Object token, String runName) {
        return token instanceof Run run ? run : new Run(runName, Context.root(), false, null);
    }
}
