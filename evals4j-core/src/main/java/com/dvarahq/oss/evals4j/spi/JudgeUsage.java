package com.dvarahq.oss.evals4j.spi;

import com.dvarahq.oss.evals4j.result.EvaluatorResult;

import java.util.Collection;

/**
 * The tokens a judge call used, as the provider reported them.
 *
 * <p>Usage is either known or absent, never guessed: an adapter that cannot tell what a call cost
 * reports no usage rather than zero, because a zero would let a budget believe the call was free.
 *
 * <p>Judge evaluators record the usage of all their calls in their result's metadata under
 * {@value #METADATA_KEY}; read it back with {@link #of(EvaluatorResult)}.
 */
public record JudgeUsage(long inputTokens, long outputTokens) {

    /** The metadata key judge evaluators record their usage under. */
    public static final String METADATA_KEY = "judge_usage";

    public JudgeUsage {
        if (inputTokens < 0 || outputTokens < 0) {
            throw new IllegalArgumentException(
                    "Token counts cannot be negative: " + inputTokens + " in, " + outputTokens + " out");
        }
    }

    public long totalTokens() {
        return inputTokens + outputTokens;
    }

    public JudgeUsage plus(JudgeUsage other) {
        return new JudgeUsage(inputTokens + other.inputTokens, outputTokens + other.outputTokens);
    }

    /**
     * The usage of several calls together, or {@code null} if any of them is unknown. A partial sum
     * would understate the cost while looking complete.
     */
    public static JudgeUsage sum(Collection<JudgeUsage> usages) {
        JudgeUsage total = new JudgeUsage(0, 0);
        for (JudgeUsage usage : usages) {
            if (usage == null) {
                return null;
            }
            total = total.plus(usage);
        }
        return total;
    }

    /**
     * From an adapter's raw counts. A missing input count, or one of zero, means the provider did not
     * report — no real call reads no tokens, and some frameworks fill in zeros when the provider was
     * silent — so it yields {@code null}. A missing output count alone is taken as zero.
     */
    public static JudgeUsage fromCounts(Number inputTokens, Number outputTokens) {
        if (inputTokens == null || inputTokens.longValue() <= 0) {
            return null;
        }
        long output = outputTokens == null ? 0 : Math.max(0, outputTokens.longValue());
        return new JudgeUsage(inputTokens.longValue(), output);
    }

    /** The usage a judge evaluator recorded on its result, or {@code null} if it recorded none. */
    public static JudgeUsage of(EvaluatorResult result) {
        return result.metadata().get(METADATA_KEY) instanceof JudgeUsage usage ? usage : null;
    }
}
