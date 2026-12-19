package com.dvarahq.oss.evals4j;

import java.util.regex.Pattern;

/**
 * Which traced call an evaluation scores, so a tracer can record the score against that call.
 *
 * <p>Scoring often runs away from the call it scores: on a background thread, or in an experiment
 * long after. By then the tracing framework's current context is gone, so the call's identity has to
 * travel with the request. This carries it without a tracing dependency: ids as the W3C Trace Context
 * hex strings that OpenTelemetry and most tracers use.
 *
 * <p>Either field group may be absent. Without a span, a tracer can still correlate a score through
 * {@code responseId}, the provider's id for the completion, such as {@code chatcmpl-123}.
 *
 * @param traceId 32 lowercase hex characters, or {@code null} together with {@code spanId}
 * @param spanId 16 lowercase hex characters, or {@code null} together with {@code traceId}
 * @param responseId the model provider's id for the scored completion; may be {@code null}
 */
public record TraceContext(String traceId, String spanId, String responseId) {

    private static final Pattern TRACE_ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern SPAN_ID = Pattern.compile("[0-9a-f]{16}");

    public TraceContext {
        if ((traceId == null) != (spanId == null)) {
            throw new IllegalArgumentException("A trace id and a span id go together; got only one of them");
        }
        if (traceId != null && !TRACE_ID.matcher(traceId).matches()) {
            throw new IllegalArgumentException(
                    "A trace id is 32 lowercase hex characters, not \"" + traceId + "\"");
        }
        if (spanId != null && !SPAN_ID.matcher(spanId).matches()) {
            throw new IllegalArgumentException(
                    "A span id is 16 lowercase hex characters, not \"" + spanId + "\"");
        }
    }

    /** The span of the scored call. */
    public static TraceContext of(String traceId, String spanId) {
        return new TraceContext(traceId, spanId, null);
    }

    /** Only the provider's id for the completion, when no span is known. */
    public static TraceContext ofResponseId(String responseId) {
        return new TraceContext(null, null, responseId);
    }

    public TraceContext withResponseId(String responseId) {
        return new TraceContext(traceId, spanId, responseId);
    }

    /** True when the scored call's span is known. */
    public boolean hasSpan() {
        return spanId != null;
    }
}
