package com.dvarahq.oss.evals4j.online;

/**
 * What {@link BackgroundScorer#submit} did with a call. Returned at once in every case; none of
 * these outcomes waits on a judge.
 */
public enum Submission {
    /** Picked by the sample rate and queued for scoring. */
    QUEUED,
    /** Not picked by the sample rate. */
    NOT_SAMPLED,
    /** Picked, but the token budget for the current period is spent. */
    BUDGET_SPENT,
    /** Picked, but the queue was full, so the call was dropped. */
    QUEUE_FULL,
    /** The runner has been closed. */
    STOPPED
}
