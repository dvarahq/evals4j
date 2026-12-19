package com.dvarahq.oss.evals4j.judge;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.ScorerOutput;
import com.dvarahq.oss.evals4j.ScorerRunner;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.result.Score;
import com.dvarahq.oss.evals4j.spi.EvalTracer;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Several judges of the same criterion, combined into one score.
 *
 * <p>One model's verdict carries that model's bias; a panel of different models, or of one model
 * with different prompts, reduces it. Pass/fail scores are decided by majority vote and numeric
 * scores by their mean.
 *
 * <p>A tied vote is not a pass. A result always carries a score, so a tie is recorded as
 * {@code false} with {@value #TIE_KEY} set to {@code true} in the metadata. Building a panel of an
 * even number of judges logs a warning, since ties are then possible.
 *
 * <p>A judge that throws does not vote, and is listed under {@value #FAILED_KEY}. The panel decides
 * from the judges that answered, as long as at least half of them did (for a panel of {@code n},
 * {@code ceil(n / 2)}); otherwise it throws, with each judge's failure attached as suppressed.
 *
 * <p>The metadata lists each judge's score under {@value #SCORES_KEY} and whether they disagreed
 * under {@value #DISAGREEMENT_KEY}. Token usage is recorded under {@link JudgeUsage#METADATA_KEY}
 * as the sum of the judges', only when every judge answered and reported its usage: a judge that
 * failed may still have spent tokens, and a partial sum would understate the cost.
 *
 * <p>The blocking path asks the judges one after another; the asynchronous path asks them all at
 * once. Each judge must produce a single result; a panel of JSON-match evaluators, which produce one
 * per key, is not supported.
 */
public final class PanelEvaluator implements Evaluator {

    private static final Logger log = LoggerFactory.getLogger(PanelEvaluator.class);

    /** The run name the panel reports under. */
    public static final String RUN_NAME = "panel";

    /** Metadata key: each judge's score, by judge name, with {@code null} for a judge that failed. */
    public static final String SCORES_KEY = "panel_scores";

    /** Metadata key: {@code true} when the judges that answered did not all give the same score. */
    public static final String DISAGREEMENT_KEY = "panel_disagreement";

    /** Metadata key: {@code true} when a pass/fail vote tied. Absent for numeric scores. */
    public static final String TIE_KEY = "panel_tie";

    /** Metadata key: the judges that threw, by name, with the error message. Absent when none did. */
    public static final String FAILED_KEY = "panel_failed";

    private final Map<String, Evaluator> judges;
    private final String feedbackKey;
    private final EvalTracer tracer;

    private PanelEvaluator(Builder builder) {
        if (builder.judges.size() < 2) {
            throw new IllegalStateException(
                    "A panel needs at least two judges, but has " + builder.judges.size());
        }
        // Insertion order is the order judges were added, which the metadata keeps.
        this.judges = Collections.unmodifiableMap(new LinkedHashMap<>(builder.judges));
        this.feedbackKey = Objects.requireNonNull(builder.feedbackKey,
                "feedbackKey is required: the key the panel's score is recorded under, usually the"
                        + " judges' own");
        // Left null when unset so ScorerRunner can fall back to an open EvalScope; see LlmAsJudge.
        this.tracer = builder.tracer;
        if (judges.size() % 2 == 0) {
            log.warn("Panel '{}' has {} judges, an even number, so a pass/fail vote can tie;"
                    + " a tie does not pass", feedbackKey, judges.size());
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public String feedbackKey() {
        return feedbackKey;
    }

    @Override
    public List<EvaluatorResult> evaluateAll(EvalRequest request) {
        return ScorerRunner.run(RUN_NAME, feedbackKey, this::score, request, tracer);
    }

    @Override
    public CompletableFuture<List<EvaluatorResult>> evaluateAllAsync(EvalRequest request) {
        return ScorerRunner.runAsync(RUN_NAME, feedbackKey, this::scoreAsync, request, tracer);
    }

    private ScorerOutput score(EvalRequest request) {
        Map<String, Vote> votes = new LinkedHashMap<>();
        judges.forEach((name, judge) -> {
            try {
                votes.put(name, Vote.of(judge.evaluate(request)));
            } catch (RuntimeException e) {
                votes.put(name, Vote.failed(e));
            }
        });
        return combine(votes);
    }

    private CompletableFuture<ScorerOutput> scoreAsync(EvalRequest request) {
        Map<String, CompletableFuture<Vote>> pending = new LinkedHashMap<>();
        judges.forEach((name, judge) -> {
            CompletableFuture<EvaluatorResult> evaluation;
            try {
                evaluation = judge.evaluateAsync(request);
            } catch (RuntimeException e) {
                // A judge that throws instead of returning a failed future still only loses its vote.
                evaluation = CompletableFuture.failedFuture(e);
            }
            pending.put(name, evaluation.handle((result, error) -> error == null
                    ? Vote.of(result)
                    : Vote.failed(error instanceof CompletionException && error.getCause() != null
                            ? error.getCause()
                            : error)));
        });
        return CompletableFuture.allOf(pending.values().toArray(CompletableFuture[]::new))
                .thenApply(ignored -> {
                    Map<String, Vote> votes = new LinkedHashMap<>();
                    pending.forEach((name, vote) -> votes.put(name, vote.join()));
                    return combine(votes);
                });
    }

    private ScorerOutput combine(Map<String, Vote> votes) {
        List<Score> answered = new ArrayList<>();
        Map<String, Object> scores = new LinkedHashMap<>();
        Map<String, Object> failed = new LinkedHashMap<>();
        List<JudgeUsage> usages = new ArrayList<>();
        votes.forEach((name, vote) -> {
            if (vote.error() == null) {
                answered.add(vote.result().score());
                scores.put(name, vote.result().score());
                usages.add(JudgeUsage.of(vote.result()));
            } else {
                scores.put(name, null);
                failed.put(name, String.valueOf(vote.error().getMessage()));
            }
        });

        int needed = (votes.size() + 1) / 2;
        if (answered.size() < needed) {
            IllegalStateException error = new IllegalStateException(
                    "Panel '" + feedbackKey + "': only " + answered.size() + " of " + votes.size()
                            + " judges answered, and at least " + needed + " must");
            votes.values().stream()
                    .map(Vote::error)
                    .filter(Objects::nonNull)
                    .forEach(error::addSuppressed);
            throw error;
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        // LinkedHashMap rather than Map.of: a judge that failed is recorded with a null score.
        metadata.put(SCORES_KEY, Collections.unmodifiableMap(scores));
        Set<Double> distinct = new LinkedHashSet<>();
        answered.forEach(score -> distinct.add(score.doubleValue()));
        metadata.put(DISAGREEMENT_KEY, distinct.size() > 1);

        Score combined;
        String comment;
        if (answered.stream().allMatch(score -> score instanceof Score.Bool)) {
            long passes = answered.stream().filter(score -> score.doubleValue() >= 1.0).count();
            long fails = answered.size() - passes;
            boolean tie = passes == fails;
            combined = Score.of(passes > fails);
            metadata.put(TIE_KEY, tie);
            comment = tie
                    ? "Tied vote: " + passes + " of " + answered.size() + " judges passed; a tie does not pass"
                    : passes + " of " + answered.size() + " judges passed";
        } else {
            // A mix of verdicts and magnitudes is averaged on the doubles, with true as 1.0.
            double mean = answered.stream().mapToDouble(Score::doubleValue).average().orElseThrow();
            combined = Score.of(mean);
            comment = "Mean of " + answered.size() + " judges' scores";
        }
        if (!failed.isEmpty()) {
            metadata.put(FAILED_KEY, Collections.unmodifiableMap(failed));
            comment += "; " + failed.size() + " of " + votes.size() + " failed and did not vote";
        }
        JudgeUsage usage = failed.isEmpty() ? JudgeUsage.sum(usages) : null;
        if (usage != null) {
            metadata.put(JudgeUsage.METADATA_KEY, usage);
        }
        return ScorerOutput.of(combined, comment, metadata);
    }

    /** One judge's answer: a result, or the error it threw instead. */
    private record Vote(EvaluatorResult result, Throwable error) {
        static Vote of(EvaluatorResult result) {
            return new Vote(result, null);
        }

        static Vote failed(Throwable error) {
            return new Vote(null, error);
        }
    }

    /** Builder for {@link PanelEvaluator}. */
    public static final class Builder {
        private final Map<String, Evaluator> judges = new LinkedHashMap<>();
        private String feedbackKey;
        private EvalTracer tracer;

        /** Adds a judge, named {@code judge_1}, {@code judge_2} and so on in the order added. */
        public Builder judge(Evaluator judge) {
            return judge("judge_" + (judges.size() + 1), judge);
        }

        /** Adds a judge under a name of your own, such as its model, for the metadata. */
        public Builder judge(String name, Evaluator judge) {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(judge, "judge");
            if (judges.putIfAbsent(name, judge) != null) {
                throw new IllegalArgumentException("A judge named '" + name + "' is already on the panel");
            }
            return this;
        }

        /** The key the panel's score is recorded under; required, and usually the judges' own. */
        public Builder feedbackKey(String feedbackKey) {
            this.feedbackKey = feedbackKey;
            return this;
        }

        public Builder tracer(EvalTracer tracer) {
            this.tracer = tracer;
            return this;
        }

        public PanelEvaluator build() {
            return new PanelEvaluator(this);
        }
    }
}
