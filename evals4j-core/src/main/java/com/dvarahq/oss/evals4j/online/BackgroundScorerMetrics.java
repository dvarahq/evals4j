package com.dvarahq.oss.evals4j.online;

/**
 * A snapshot of what a {@link BackgroundScorer} has done since it was built.
 *
 * <p>Every submitted call ends in exactly one bucket: not sampled, skipped for budget, dropped for a
 * full queue, rejected as stopped, or sampled and queued. A queued call is later either scored or
 * failed, so {@code queued - scored - failed} is the work still waiting or running.
 *
 * @param submitted every call passed to {@code submit}
 * @param sampled calls picked by the sample rate, whatever happened to them next
 * @param queued sampled calls accepted for scoring
 * @param skippedForBudget sampled calls refused because the period's token budget was spent
 * @param droppedQueueFull sampled calls dropped because the queue was full
 * @param rejectedStopped calls submitted after the runner was closed
 * @param scored queued calls whose every evaluator finished, counted once the result callback returns
 * @param failed queued calls where an evaluator threw, counted once the error callback returns
 * @param inputTokens judge input tokens reported by scored calls
 * @param outputTokens judge output tokens reported by scored calls
 * @param resultsWithoutUsage evaluator results that reported no token usage, which the budget
 *     therefore could not count; non-zero means the budget is understating what was spent
 * @param budgetSpent whether the current period's budget is used up, so sampling is paused
 */
public record BackgroundScorerMetrics(
        long submitted,
        long sampled,
        long queued,
        long skippedForBudget,
        long droppedQueueFull,
        long rejectedStopped,
        long scored,
        long failed,
        long inputTokens,
        long outputTokens,
        long resultsWithoutUsage,
        boolean budgetSpent) {

    /** Input and output tokens together. */
    public long tokensSpent() {
        return inputTokens + outputTokens;
    }

    /** Calls dropped for any reason after being sampled: a spent budget or a full queue. */
    public long dropped() {
        return skippedForBudget + droppedQueueFull;
    }
}
