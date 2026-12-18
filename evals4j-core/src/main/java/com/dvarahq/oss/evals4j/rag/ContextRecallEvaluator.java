package com.dvarahq.oss.evals4j.rag;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.ScorerOutput;
import com.dvarahq.oss.evals4j.ScorerRunner;
import com.dvarahq.oss.evals4j.prompt.PromptValues;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.spi.EvalTracer;
import com.dvarahq.oss.evals4j.spi.JudgeModel;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Scores how much of what a reference answer needs the retrieved passages contain.
 *
 * <pre>{@code
 * ContextRecallEvaluator recall = ContextRecallEvaluator.builder().model(judgeModel).build();
 *
 * EvaluatorResult result = recall.evaluate(EvalRequest.builder()
 *         .inputs(question)
 *         .referenceOutputs(expectedAnswer)
 *         .variable("context", retrievedPassages)   // a List<String>, or one String
 *         .build());
 * }</pre>
 *
 * <p>The judge splits the reference answer into claims, then checks them all against the passages;
 * the score is the share the passages support. A low score means retrieval missed something the
 * answer needed, whatever the generator later did with it — which is why this reads the reference
 * answer, not the system's own output. The system's output is not used.
 *
 * <p>This is {@link FaithfulnessEvaluator}'s check run on the reference answer: the same two judge
 * calls, the same prompts and the same metadata. A claim the passages contradict counts as not
 * covered, and is also counted under {@code contradicted}.
 *
 * <p>This is evals4j's own evaluator, with no OpenEvals counterpart. See PARITY.md.
 */
public final class ContextRecallEvaluator implements Evaluator {

    /** The key results are recorded under unless {@link Builder#feedbackKey} says otherwise. */
    public static final String FEEDBACK_KEY = "context_recall";

    /** How many claims are checked when {@link Builder#maxClaims} is not set. */
    public static final int DEFAULT_MAX_CLAIMS = FaithfulnessEvaluator.DEFAULT_MAX_CLAIMS;

    private final ClaimCheck check;
    private final String feedbackKey;
    private final EvalTracer tracer;

    private ContextRecallEvaluator(Builder builder) {
        JudgeModel model = Objects.requireNonNull(builder.model, "A judge model is required — call .model(...)");
        this.check = new ClaimCheck(model, builder.maxClaims, "reference answer");
        this.feedbackKey = builder.feedbackKey;
        // Left null when unset so ScorerRunner can fall back to an open EvalScope; see LlmAsJudge.
        this.tracer = builder.tracer;
    }

    public static Builder builder() {
        return new Builder();
    }

    public String feedbackKey() {
        return feedbackKey;
    }

    @Override
    public List<EvaluatorResult> evaluateAll(EvalRequest request) {
        return ScorerRunner.run(FEEDBACK_KEY, feedbackKey, this::score, request, tracer);
    }

    @Override
    public CompletableFuture<List<EvaluatorResult>> evaluateAllAsync(EvalRequest request) {
        return ScorerRunner.runAsync(FEEDBACK_KEY, feedbackKey, this::scoreAsync, request, tracer);
    }

    private ScorerOutput score(EvalRequest request) {
        String reference = reference(request);
        return check.score(RagSupport.question(request), reference, RagSupport.passages(request));
    }

    private CompletableFuture<ScorerOutput> scoreAsync(EvalRequest request) {
        // Read before any call, so a missing input fails the same way as the blocking path.
        String reference = reference(request);
        List<String> passages = RagSupport.passages(request);
        return check.scoreAsync(RagSupport.question(request), reference, passages);
    }

    private static String reference(EvalRequest request) {
        if (request.referenceOutputs() == null) {
            // Recall is measured against what the answer should contain; without a reference there
            // is nothing to measure, and scoring the system's own output instead would be a
            // different metric under this one's name.
            throw new IllegalArgumentException(
                    "Context recall needs a reference answer: pass it as referenceOutputs. To score the "
                            + "system's own answer against the context, use FaithfulnessEvaluator.");
        }
        return PromptValues.stringify(request.referenceOutputs());
    }

    /** Builder for {@link ContextRecallEvaluator}. */
    public static final class Builder {
        private JudgeModel model;
        private int maxClaims = DEFAULT_MAX_CLAIMS;
        private String feedbackKey = FEEDBACK_KEY;
        private EvalTracer tracer;

        public Builder model(JudgeModel model) {
            this.model = model;
            return this;
        }

        /**
         * The most claims of the reference answer checked; later ones are counted under
         * {@code claims_unchecked} but not scored. Defaults to
         * {@value ContextRecallEvaluator#DEFAULT_MAX_CLAIMS}.
         */
        public Builder maxClaims(int maxClaims) {
            if (maxClaims < 1) {
                throw new IllegalArgumentException("maxClaims must be at least 1, but was " + maxClaims);
            }
            this.maxClaims = maxClaims;
            return this;
        }

        /** The key the score is recorded under. Defaults to {@value ContextRecallEvaluator#FEEDBACK_KEY}. */
        public Builder feedbackKey(String feedbackKey) {
            this.feedbackKey = Objects.requireNonNull(feedbackKey, "feedbackKey");
            return this;
        }

        public Builder tracer(EvalTracer tracer) {
            this.tracer = tracer;
            return this;
        }

        public ContextRecallEvaluator build() {
            return new ContextRecallEvaluator(this);
        }
    }
}
