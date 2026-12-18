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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * <p>This is evals4j's own evaluator: OpenEvals has nothing like it, and its prompts are not part of
 * the upstream catalog or its parity checks. See PARITY.md.
 */
public final class FaithfulnessEvaluator implements Evaluator {

    /** The key results are recorded under unless {@link Builder#feedbackKey} says otherwise. */
    public static final String FEEDBACK_KEY = "faithfulness";

    /** The request variable holding the retrieved passages. */
    public static final String CONTEXT_VARIABLE = "context";

    /** How many claims are checked when {@link Builder#maxClaims} is not set. */
    public static final int DEFAULT_MAX_CLAIMS = 30;

    static final String CLAIMS_PROMPT = load("FAITHFULNESS_CLAIMS_PROMPT.txt");
    static final String VERDICTS_PROMPT = load("FAITHFULNESS_VERDICTS_PROMPT.txt");

    /** What the context says about one claim, spelled as the judge is asked to spell it. */
    public enum Verdict {
        SUPPORTED,
        CONTRADICTED,
        NOT_MENTIONED;

        public String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }

        static Verdict fromWire(String value) {
            for (Verdict verdict : values()) {
                if (verdict.wireName().equals(value)) {
                    return verdict;
                }
            }
            throw new JudgeModel.JudgeInvocationException(
                    "The judge returned an unknown verdict \"" + value + "\"; expected one of "
                            + "supported, contradicted, not_mentioned");
        }
    }

    private static final JsonNode CLAIMS_SCHEMA = claimsSchema();
    private static final JsonNode VERDICTS_SCHEMA = verdictsSchema();

    /** Shown for {@code {inputs}} when no question was given; the question only helps resolve references. */
    private static final String NO_QUESTION = "(no question given)";

    private final JudgeModel model;
    private final int maxClaims;
    private final String feedbackKey;
    private final EvalTracer tracer;

    private FaithfulnessEvaluator(Builder builder) {
        this.model = Objects.requireNonNull(builder.model, "A judge model is required — call .model(...)");
        this.maxClaims = builder.maxClaims;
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
        Inputs in = Inputs.of(request);
        List<String> claims = readClaims(model.invokeStructured(claimsPrompt(in), CLAIMS_SCHEMA));
        if (claims.isEmpty()) {
            return noClaims();
        }
        List<String> checked = claims.subList(0, Math.min(claims.size(), maxClaims));
        if (in.passages().isEmpty()) {
            return withoutContext(claims, checked);
        }
        JsonNode verdicts = model.invokeStructured(verdictsPrompt(in, checked), VERDICTS_SCHEMA);
        return toOutput(claims, checked, in.passages(), verdicts);
    }

    private CompletableFuture<ScorerOutput> scoreAsync(EvalRequest request) {
        // Validated before any call, so a missing variable fails the same way as the blocking path.
        Inputs in = Inputs.of(request);
        return model.invokeStructuredAsync(claimsPrompt(in), CLAIMS_SCHEMA).thenCompose(response -> {
            List<String> claims = readClaims(response);
            if (claims.isEmpty()) {
                return CompletableFuture.completedFuture(noClaims());
            }
            List<String> checked = claims.subList(0, Math.min(claims.size(), maxClaims));
            if (in.passages().isEmpty()) {
                return CompletableFuture.completedFuture(withoutContext(claims, checked));
            }
            return model.invokeStructuredAsync(verdictsPrompt(in, checked), VERDICTS_SCHEMA)
                    .thenApply(verdicts -> toOutput(claims, checked, in.passages(), verdicts));
        });
    }

    /** The request's question, answer and passages, read once and checked up front. */
    private record Inputs(String question, String answer, List<String> passages) {

        static Inputs of(EvalRequest request) {
            if (request.outputs() == null) {
                throw new PromptTemplate.MissingPromptVariableException("outputs");
            }
            if (!request.variables().containsKey(CONTEXT_VARIABLE)) {
                throw new PromptTemplate.MissingPromptVariableException(CONTEXT_VARIABLE);
            }
            String question = request.inputs() == null
                    ? NO_QUESTION
                    : PromptValues.stringify(request.inputs());
            return new Inputs(
                    question,
                    PromptValues.stringify(request.outputs()),
                    passages(request.variables().get(CONTEXT_VARIABLE)));
        }

        /**
         * A collection is one passage per element, so a verdict can name the passage that decided
         * it; anything else is a single passage. Blank passages are dropped — they can decide
         * nothing, and numbering them would shift every passage number after them.
         */
        private static List<String> passages(Object context) {
            List<String> passages = new ArrayList<>();
            if (context instanceof Collection<?> items) {
                for (Object item : items) {
                    addIfPresent(passages, item);
                }
            } else {
                addIfPresent(passages, context);
            }
            return List.copyOf(passages);
        }

        private static void addIfPresent(List<String> passages, Object item) {
            if (item != null) {
                String text = PromptValues.stringify(item);
                if (!text.isBlank()) {
                    passages.add(text);
                }
            }
        }
    }

    private static List<ChatMessage> claimsPrompt(Inputs in) {
        return List.of(ChatMessage.user(PromptTemplate.format(
                CLAIMS_PROMPT, Map.of("inputs", in.question(), "outputs", in.answer()))));
    }

    private static List<ChatMessage> verdictsPrompt(Inputs in, List<String> claims) {
        return List.of(ChatMessage.user(PromptTemplate.format(
                VERDICTS_PROMPT,
                Map.of("context", numbered(in.passages()), "claims", numbered(claims)))));
    }

    /** Numbered from 1, which is what the judge cites and what the metadata reports. */
    private static String numbered(List<String> items) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                text.append("\n\n");
            }
            text.append('[').append(i + 1).append("] ").append(items.get(i));
        }
        return text.toString();
    }

    private static List<String> readClaims(JsonNode response) {
        JsonNode claims = response == null ? null : response.get("claims");
        if (claims == null || !claims.isArray()) {
            throw new JudgeModel.JudgeInvocationException(
                    "The judge response has no 'claims' list: " + response);
        }
        List<String> texts = new ArrayList<>();
        for (JsonNode claim : claims) {
            String text = claim.asText("").strip();
            if (!text.isEmpty()) {
                texts.add(text);
            }
        }
        return List.copyOf(texts);
    }

    /** One checked claim, as the metadata reports it. */
    private record Checked(String claim, Verdict verdict, Integer passage, String reasoning) {

        Map<String, Object> toMap() {
            // LinkedHashMap rather than Map.of: passage is null for a claim nothing decided.
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("claim", claim);
            map.put("verdict", verdict.wireName());
            map.put("passage", passage);
            map.put("reasoning", reasoning);
            return map;
        }
    }

    private ScorerOutput toOutput(
            List<String> claims, List<String> checked, List<String> passages, JsonNode response) {
        JsonNode verdicts = response == null ? null : response.get("verdicts");
        if (verdicts == null || !verdicts.isArray()) {
            throw new JudgeModel.JudgeInvocationException(
                    "The judge response has no 'verdicts' list: " + response);
        }

        // Matched by claim number rather than by position, so a judge that reorders its answer, or
        // repeats a claim, is still read correctly. The first verdict for a number wins.
        Map<Integer, JsonNode> byNumber = new HashMap<>();
        for (JsonNode verdict : verdicts) {
            byNumber.putIfAbsent(verdict.path("claim").asInt(-1), verdict);
        }

        List<Checked> results = new ArrayList<>(checked.size());
        for (int number = 1; number <= checked.size(); number++) {
            JsonNode verdict = byNumber.get(number);
            if (verdict == null) {
                // A missing verdict cannot be scored as either outcome without guessing.
                throw new JudgeModel.JudgeInvocationException(
                        "The judge returned no verdict for claim " + number + " of " + checked.size()
                                + ": " + response);
            }
            Verdict value = Verdict.fromWire(verdict.path("verdict").asText());
            int passage = verdict.path("passage").asInt(0);
            // A passage number outside the list is a citation slip, not a reason to discard the
            // verdict, so it is recorded as unknown rather than failing the evaluation.
            Integer cited = value == Verdict.NOT_MENTIONED || passage < 1 || passage > passages.size()
                    ? null
                    : passage;
            String reasoning = verdict.path("reasoning").asText(null);
            results.add(new Checked(checked.get(number - 1), value, cited, reasoning));
        }
        return summarise(claims.size(), results, 2);
    }

    /** With nothing retrieved, nothing can be supported; asking the judge would only cost a call. */
    private ScorerOutput withoutContext(List<String> claims, List<String> checked) {
        List<Checked> results = new ArrayList<>(checked.size());
        for (String claim : checked) {
            results.add(new Checked(claim, Verdict.NOT_MENTIONED, null, "No context was retrieved."));
        }
        return summarise(claims.size(), results, 1);
    }

    /**
     * An answer that asserts nothing — "I don't know" — says nothing the context could contradict,
     * so it scores 1.0. A test that wants to catch evasive answers should pair this with a
     * helpfulness judge rather than read a refusal as unfaithful.
     */
    private ScorerOutput noClaims() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("no_claims", true);
        metadata.put("claim_count", 0);
        metadata.put("judge_calls", 1);
        return ScorerOutput.of(Score.of(1.0), "The answer makes no claims to check.", metadata);
    }

    private ScorerOutput summarise(int claimCount, List<Checked> results, int judgeCalls) {
        int supported = 0;
        int contradicted = 0;
        int notMentioned = 0;
        List<Map<String, Object>> claims = new ArrayList<>(results.size());
        List<String> unsupported = new ArrayList<>();
        for (Checked result : results) {
            claims.add(result.toMap());
            switch (result.verdict()) {
                case SUPPORTED -> supported++;
                case CONTRADICTED -> {
                    contradicted++;
                    unsupported.add(describe(result));
                }
                case NOT_MENTIONED -> {
                    notMentioned++;
                    unsupported.add(describe(result));
                }
            }
        }
        int unchecked = claimCount - results.size();

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("claims", claims);
        metadata.put("claim_count", claimCount);
        metadata.put("claims_checked", results.size());
        metadata.put("claims_unchecked", unchecked);
        metadata.put("supported", supported);
        metadata.put("contradicted", contradicted);
        metadata.put("not_mentioned", notMentioned);
        metadata.put("judge_calls", judgeCalls);

        StringBuilder comment = new StringBuilder()
                .append(supported).append(" of ").append(results.size())
                .append(results.size() == 1 ? " claim" : " claims")
                .append(" supported by the context.");
        if (!unsupported.isEmpty()) {
            comment.append(" Unsupported:");
            unsupported.forEach(line -> comment.append("\n- ").append(line));
        }
        if (unchecked > 0) {
            comment.append("\n").append(unchecked).append(unchecked == 1 ? " claim" : " claims")
                    .append(" beyond maxClaims (").append(maxClaims).append(") not checked.");
        }

        return ScorerOutput.of(
                Score.of((double) supported / results.size()), comment.toString(), metadata);
    }

    private static String describe(Checked result) {
        String label = result.verdict() == Verdict.CONTRADICTED ? "contradicted" : "not mentioned";
        String where = result.passage() == null ? "" : " by passage " + result.passage();
        return "\"" + result.claim() + "\" (" + label + where + ")";
    }

    private static JsonNode claimsSchema() {
        ObjectNode schema = Json.object();
        schema.put("type", "object");
        ObjectNode claims = schema.putObject("properties").putObject("claims");
        claims.put("type", "array");
        claims.put("description", "The answer's claims, each short and standalone. Empty if it makes none.");
        claims.putObject("items").put("type", "string");
        schema.putArray("required").add("claims");
        schema.put("additionalProperties", false);
        return JudgeSchemas.named(schema, "claims", "The factual claims the answer makes.");
    }

    private static JsonNode verdictsSchema() {
        ObjectNode item = Json.object();
        item.put("type", "object");
        ObjectNode properties = item.putObject("properties");
        properties.putObject("claim")
                .put("type", "integer")
                .put("description", "The number of the claim this verdict is for.");
        // Before the verdict, for the reason JudgeSchemas gives: a model writing fields in order
        // commits to its reasoning before its answer.
        properties.putObject("reasoning")
                .put("type", "string")
                .put("description", "Why the context does or does not support the claim.");
        ObjectNode verdict = properties.putObject("verdict");
        verdict.put("type", "string");
        ArrayNode values = verdict.putArray("enum");
        for (Verdict value : Verdict.values()) {
            values.add(value.wireName());
        }
        // An integer with 0 for "none" rather than a nullable one: strict structured-output modes
        // differ in how they accept a null, and every provider accepts an integer.
        properties.putObject("passage")
                .put("type", "integer")
                .put("description", "The number of the passage that decided the verdict, or 0 if none did.");
        ArrayNode required = item.putArray("required");
        required.add("claim").add("reasoning").add("verdict").add("passage");
        item.put("additionalProperties", false);

        ObjectNode schema = Json.object();
        schema.put("type", "object");
        ObjectNode list = schema.putObject("properties").putObject("verdicts");
        list.put("type", "array");
        list.set("items", item);
        schema.putArray("required").add("verdicts");
        schema.put("additionalProperties", false);
        return JudgeSchemas.named(schema, "verdicts", "One verdict per claim.");
    }

    private static String load(String name) {
        String path = "/com/dvarahq/oss/evals4j/rag/" + name;
        try (InputStream in = FaithfulnessEvaluator.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Missing prompt resource on the classpath: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read prompt resource: " + path, e);
        }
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
