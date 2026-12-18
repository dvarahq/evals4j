package com.dvarahq.oss.evals4j.rag;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.ScorerOutput;
import com.dvarahq.oss.evals4j.ScorerRunner;
import com.dvarahq.oss.evals4j.internal.Json;
import com.dvarahq.oss.evals4j.judge.JudgeSchemas;
import com.dvarahq.oss.evals4j.message.ChatMessage;
import com.dvarahq.oss.evals4j.prompt.PromptTemplate;
import com.dvarahq.oss.evals4j.prompt.PromptValues;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.result.Score;
import com.dvarahq.oss.evals4j.spi.EvalTracer;
import com.dvarahq.oss.evals4j.spi.JudgeModel;
import com.dvarahq.oss.evals4j.spi.JudgeResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Scores whether retrieval ranked the useful passages first.
 *
 * <pre>{@code
 * ContextPrecisionEvaluator precision = ContextPrecisionEvaluator.builder().model(judgeModel).build();
 *
 * EvaluatorResult result = precision.evaluate(EvalRequest.builder()
 *         .inputs(question)
 *         .referenceOutputs(expectedAnswer)          // optional
 *         .variable("context", retrievedPassages)    // a List<String>, in rank order
 *         .build());
 * }</pre>
 *
 * <p>In one call the judge marks each passage useful or not for answering the question. The score is
 * the <strong>average precision</strong> over the ranks of the useful passages: for each useful
 * passage, the share of passages up to and including it that are useful, averaged. A useful passage
 * at rank 1 therefore counts for more than one at rank 10, and a list whose useful passages all come
 * first scores 1.0 however many useless ones follow. Retrieval that found nothing useful scores 0.0.
 *
 * <p>The passages must be in rank order, best first — that order is what is being scored. The
 * judge is told to ignore it, so a passage's verdict does not depend on where it sits.
 *
 * <p>A reference answer is optional. With one, a passage is useful if it supports any part of that
 * answer, which is a sharper test than usefulness to the question alone. The system's own output is
 * not used: precision measures retrieval, not generation.
 *
 * <p>This is evals4j's own evaluator, with no OpenEvals counterpart. See PARITY.md.
 */
public final class ContextPrecisionEvaluator implements Evaluator {

    /** The key results are recorded under unless {@link Builder#feedbackKey} says otherwise. */
    public static final String FEEDBACK_KEY = "context_precision";

    static final String PROMPT = RagSupport.loadPrompt("CONTEXT_PRECISION_PROMPT.txt");

    private static final JsonNode SCHEMA = schema();

    /** Shown for {@code {reference}} when none was given. */
    private static final String NO_REFERENCE = "(no reference answer given)";

    private final JudgeModel model;
    private final String feedbackKey;
    private final EvalTracer tracer;

    private ContextPrecisionEvaluator(Builder builder) {
        this.model = Objects.requireNonNull(builder.model, "A judge model is required — call .model(...)");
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
        List<ChatMessage> prompt = prompt(request, passages);
        if (passages.isEmpty()) {
            return noPassages();
        }
        JudgeResponse judged = model.invokeStructuredWithUsage(prompt, SCHEMA);
        return RagSupport.withUsage(toOutput(passages.size(), judged.json()), judged.usage());
    }

    private CompletableFuture<ScorerOutput> scoreAsync(EvalRequest request) {
        // Built before any call, so a missing input fails the same way as the blocking path.
        List<String> passages = RagSupport.passages(request);
        List<ChatMessage> prompt = prompt(request, passages);
        if (passages.isEmpty()) {
            return CompletableFuture.completedFuture(noPassages());
        }
        return model.invokeStructuredWithUsageAsync(prompt, SCHEMA)
                .thenApply(judged -> RagSupport.withUsage(toOutput(passages.size(), judged.json()), judged.usage()));
    }

    private static List<ChatMessage> prompt(EvalRequest request, List<String> passages) {
        if (request.inputs() == null) {
            // Usefulness is relative to a question; without one the judge would be guessing at it.
            throw new IllegalArgumentException(
                    "Context precision needs the question the passages were retrieved for: pass it as inputs.");
        }
        String reference = request.referenceOutputs() == null
                ? NO_REFERENCE
                : PromptValues.stringify(request.referenceOutputs());
        return List.of(ChatMessage.user(PromptTemplate.format(PROMPT, Map.of(
                "inputs", PromptValues.stringify(request.inputs()),
                "reference", reference,
                "context", RagSupport.numbered(passages)))));
    }

    /**
     * Nothing retrieved scores 0.0 rather than failing: an empty result is something a retriever
     * really does, and it is exactly what this metric exists to catch.
     */
    private static ScorerOutput noPassages() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("no_passages", true);
        metadata.put("passage_count", 0);
        metadata.put("useful", 0);
        metadata.put("judge_calls", 0);
        return ScorerOutput.of(Score.of(0.0), "No passages were retrieved.", metadata);
    }

    private static ScorerOutput toOutput(int passageCount, JsonNode response) {
        JsonNode verdicts = response == null ? null : response.get("verdicts");
        if (verdicts == null || !verdicts.isArray()) {
            throw new JudgeModel.JudgeInvocationException(
                    "The judge response has no 'verdicts' list: " + response);
        }
        // Matched by passage number rather than position, as ClaimCheck matches claims.
        Map<Integer, JsonNode> byNumber = new HashMap<>();
        for (JsonNode verdict : verdicts) {
            byNumber.putIfAbsent(verdict.path("passage").asInt(-1), verdict);
        }

        List<Map<String, Object>> passages = new ArrayList<>(passageCount);
        List<Integer> usefulRanks = new ArrayList<>();
        double precisionSum = 0.0;
        for (int rank = 1; rank <= passageCount; rank++) {
            JsonNode verdict = byNumber.get(rank);
            if (verdict == null) {
                throw new JudgeModel.JudgeInvocationException(
                        "The judge returned no verdict for passage " + rank + " of " + passageCount
                                + ": " + response);
            }
            JsonNode usefulNode = verdict.get("useful");
            if (usefulNode == null || !usefulNode.isBoolean()) {
                throw new JudgeModel.JudgeInvocationException(
                        "The judge's verdict for passage " + rank + " has no boolean 'useful': " + verdict);
            }
            boolean useful = usefulNode.asBoolean();
            if (useful) {
                usefulRanks.add(rank);
                // Precision at this rank: useful passages so far over passages so far.
                precisionSum += (double) usefulRanks.size() / rank;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("passage", rank);
            entry.put("useful", useful);
            entry.put("reasoning", verdict.path("reasoning").asText(null));
            passages.add(entry);
        }

        double score = usefulRanks.isEmpty() ? 0.0 : precisionSum / usefulRanks.size();

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("passages", passages);
        metadata.put("passage_count", passageCount);
        metadata.put("useful", usefulRanks.size());
        metadata.put("useful_ranks", List.copyOf(usefulRanks));
        metadata.put("judge_calls", 1);

        String comment = usefulRanks.isEmpty()
                ? "None of the " + passageCount + " passages is useful for the question."
                : usefulRanks.size() + " of " + passageCount + " passages useful, at "
                        + (usefulRanks.size() == 1 ? "rank " : "ranks ")
                        + String.join(", ", usefulRanks.stream().map(String::valueOf).toList()) + ".";
        return ScorerOutput.of(Score.of(score), comment, metadata);
    }

    private static JsonNode schema() {
        ObjectNode item = Json.object();
        item.put("type", "object");
        ObjectNode properties = item.putObject("properties");
        properties.putObject("passage")
                .put("type", "integer")
                .put("description", "The number of the passage this verdict is for.");
        // Before the verdict, for the reason JudgeSchemas gives.
        properties.putObject("reasoning")
                .put("type", "string")
                .put("description", "Why the passage does or does not help answer the question.");
        properties.putObject("useful")
                .put("type", "boolean")
                .put("description", "True if the passage helps answer the question.");
        ArrayNode required = item.putArray("required");
        required.add("passage").add("reasoning").add("useful");
        item.put("additionalProperties", false);

        ObjectNode schema = Json.object();
        schema.put("type", "object");
        ObjectNode list = schema.putObject("properties").putObject("verdicts");
        list.put("type", "array");
        list.set("items", item);
        schema.putArray("required").add("verdicts");
        schema.put("additionalProperties", false);
        return JudgeSchemas.named(schema, "verdicts", "One verdict per passage.");
    }

    /** Builder for {@link ContextPrecisionEvaluator}. */
    public static final class Builder {
        private JudgeModel model;
        private String feedbackKey = FEEDBACK_KEY;
        private EvalTracer tracer;

        public Builder model(JudgeModel model) {
            this.model = model;
            return this;
        }

        /** The key the score is recorded under. Defaults to {@value ContextPrecisionEvaluator#FEEDBACK_KEY}. */
        public Builder feedbackKey(String feedbackKey) {
            this.feedbackKey = Objects.requireNonNull(feedbackKey, "feedbackKey");
            return this;
        }

        public Builder tracer(EvalTracer tracer) {
            this.tracer = tracer;
            return this;
        }

        public ContextPrecisionEvaluator build() {
            return new ContextPrecisionEvaluator(this);
        }
    }
}
