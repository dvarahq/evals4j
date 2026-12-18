package com.dvarahq.oss.evals4j.rag;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.ScorerOutput;
import com.dvarahq.oss.evals4j.ScorerRunner;
import com.dvarahq.oss.evals4j.prompt.PromptTemplate;
import com.dvarahq.oss.evals4j.prompt.PromptValues;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.spi.EvalTracer;
import com.dvarahq.oss.evals4j.spi.JudgeModel;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Scores how much of a RAG answer the retrieved context supports, claim by claim.
 *
 * <pre>{@code
 * FaithfulnessEvaluator faithfulness = FaithfulnessEvaluator.builder().model(judgeModel).build();
 *
 * EvaluatorResult result = faithfulness.evaluate(EvalRequest.builder()
 *         .inputs(question)
 *         .outputs(answer)
 *         .variable("context", retrievedPassages)   // a List<String>, or one String
 *         .build());
 * }</pre>
 *
 * <p>{@code RAG_GROUNDEDNESS_PROMPT} gives one verdict for a whole answer, so a long answer with one
 * wrong sentence and a short answer that is wholly made up can both come back {@code false}. This
 * evaluator asks the judge to split the answer into standalone claims, then to check every claim
 * against the context, and scores the share the context supports. The score is graded, and the
 * metadata says which claim failed and which passage decided it.
 *
 * <p><strong>Two judge calls per evaluation</strong>, however many claims there are: one to list the
 * claims, one to check them all. Checking each claim in its own call would judge each in isolation,
 * but would cost up to {@value #DEFAULT_MAX_CLAIMS} + 1 calls, for a gain no evaluation here has
 * shown.
 *
 * <p>A claim the context <em>contradicts</em> counts as unsupported, the same as one it does not
 * mention. Contradictions are also counted on their own under {@code contradicted}, because a test
 * may want to fail on any contradiction whatever the score.
 *
 * <p>{@link ContextRecallEvaluator} runs the same check on the reference answer instead.
 *
 * <p>This is evals4j's own evaluator: OpenEvals has nothing like it, and its prompts are not part of
 * the upstream catalog or its parity checks. See PARITY.md.
 */
public final class FaithfulnessEvaluator implements Evaluator {

    /** The key results are recorded under unless {@link Builder#feedbackKey} says otherwise. */
    public static final String FEEDBACK_KEY = "faithfulness";

    /** The request variable holding the retrieved passages. */
    public static final String CONTEXT_VARIABLE = RagSupport.CONTEXT_VARIABLE;

    /** How many claims are checked when {@link Builder#maxClaims} is not set. */
    public static final int DEFAULT_MAX_CLAIMS = 30;

    private final ClaimCheck check;
    private final String feedbackKey;
    private final EvalTracer tracer;

    private FaithfulnessEvaluator(Builder builder) {
        JudgeModel model = Objects.requireNonNull(builder.model, "A judge model is required — call .model(...)");
        this.check = new ClaimCheck(model, builder.maxClaims, "answer");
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
        List<String> passages = RagSupport.passages(request);
        return check.score(RagSupport.question(request), answer(request), passages);
    }

    private CompletableFuture<ScorerOutput> scoreAsync(EvalRequest request) {
        // Read before any call, so a missing variable fails the same way as the blocking path.
        List<String> passages = RagSupport.passages(request);
        return check.scoreAsync(RagSupport.question(request), answer(request), passages);
    }

    private static String answer(EvalRequest request) {
        if (request.outputs() == null) {
            throw new PromptTemplate.MissingPromptVariableException("outputs");
        }
        return PromptValues.stringify(request.outputs());
    }

    /** Builder for {@link FaithfulnessEvaluator}. */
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
         * The most claims checked per answer; later ones are counted under
         * {@code claims_unchecked} but not scored. Defaults to
         * {@value FaithfulnessEvaluator#DEFAULT_MAX_CLAIMS}.
         */
        public Builder maxClaims(int maxClaims) {
            if (maxClaims < 1) {
                throw new IllegalArgumentException("maxClaims must be at least 1, but was " + maxClaims);
            }
            this.maxClaims = maxClaims;
            return this;
        }

        /** The key the score is recorded under. Defaults to {@value FaithfulnessEvaluator#FEEDBACK_KEY}. */
        public Builder feedbackKey(String feedbackKey) {
            this.feedbackKey = Objects.requireNonNull(feedbackKey, "feedbackKey");
            return this;
        }

        public Builder tracer(EvalTracer tracer) {
            this.tracer = tracer;
            return this;
        }

        public FaithfulnessEvaluator build() {
            return new FaithfulnessEvaluator(this);
        }
    }
}
