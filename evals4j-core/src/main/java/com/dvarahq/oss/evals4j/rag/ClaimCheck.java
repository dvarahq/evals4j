package com.dvarahq.oss.evals4j.rag;

import com.dvarahq.oss.evals4j.ScorerOutput;
import com.dvarahq.oss.evals4j.internal.Json;
import com.dvarahq.oss.evals4j.judge.JudgeSchemas;
import com.dvarahq.oss.evals4j.message.ChatMessage;
import com.dvarahq.oss.evals4j.prompt.PromptTemplate;
import com.dvarahq.oss.evals4j.result.Score;
import com.dvarahq.oss.evals4j.spi.JudgeModel;
import com.dvarahq.oss.evals4j.spi.JudgeResponse;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Splits a text into claims and checks them against retrieved passages: two judge calls, however
 * many claims there are.
 *
 * <p>Faithfulness runs it on the answer — how much of what was said does the context support?
 * Context recall runs it on the reference answer — how much of what should have been said did
 * retrieval find? The judging is identical; only the text and the reading of the score differ, so
 * the two share this and its prompts.
 */
final class ClaimCheck {

    static final String CLAIMS_PROMPT = RagSupport.loadPrompt("FAITHFULNESS_CLAIMS_PROMPT.txt");
    static final String VERDICTS_PROMPT = RagSupport.loadPrompt("FAITHFULNESS_VERDICTS_PROMPT.txt");

    private static final JsonNode CLAIMS_SCHEMA = claimsSchema();
    private static final JsonNode VERDICTS_SCHEMA = verdictsSchema();

    /** What the context says about one claim, spelled as the judge is asked to spell it. */
    enum Verdict {
        SUPPORTED,
        CONTRADICTED,
        NOT_MENTIONED;

        String wireName() {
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

    private final JudgeModel model;
    private final int maxClaims;
    private final String subject;

    /**
     * @param subject what the checked text is, for the comment: "answer" or "reference answer"
     */
    ClaimCheck(JudgeModel model, int maxClaims, String subject) {
        this.model = model;
        this.maxClaims = maxClaims;
        this.subject = subject;
    }

    ScorerOutput score(String question, String text, List<String> passages) {
        JudgeResponse split = model.invokeStructuredWithUsage(claimsPrompt(question, text), CLAIMS_SCHEMA);
        List<String> claims = readClaims(split.json());
        if (claims.isEmpty()) {
            return RagSupport.withUsage(noClaims(), split.usage());
        }
        List<String> checked = claims.subList(0, Math.min(claims.size(), maxClaims));
        if (passages.isEmpty()) {
            return RagSupport.withUsage(withoutContext(claims, checked), split.usage());
        }
        JudgeResponse verdicts = model.invokeStructuredWithUsage(verdictsPrompt(passages, checked), VERDICTS_SCHEMA);
        return RagSupport.withUsage(
                toOutput(claims, checked, passages, verdicts.json()), bothCalls(split, verdicts));
    }

    CompletableFuture<ScorerOutput> scoreAsync(String question, String text, List<String> passages) {
        return model.invokeStructuredWithUsageAsync(claimsPrompt(question, text), CLAIMS_SCHEMA).thenCompose(split -> {
            List<String> claims = readClaims(split.json());
            if (claims.isEmpty()) {
                return CompletableFuture.completedFuture(RagSupport.withUsage(noClaims(), split.usage()));
            }
            List<String> checked = claims.subList(0, Math.min(claims.size(), maxClaims));
            if (passages.isEmpty()) {
                return CompletableFuture.completedFuture(
                        RagSupport.withUsage(withoutContext(claims, checked), split.usage()));
            }
            return model.invokeStructuredWithUsageAsync(verdictsPrompt(passages, checked), VERDICTS_SCHEMA)
                    .thenApply(verdicts -> RagSupport.withUsage(
                            toOutput(claims, checked, passages, verdicts.json()), bothCalls(split, verdicts)));
        });
    }

    /** Both calls' usage, or unknown if either is: a partial sum would understate the cost. */
    private static JudgeUsage bothCalls(JudgeResponse split, JudgeResponse verdicts) {
        return JudgeUsage.sum(Arrays.asList(split.usage(), verdicts.usage()));
    }

    private static List<ChatMessage> claimsPrompt(String question, String text) {
        return List.of(ChatMessage.user(PromptTemplate.format(
                CLAIMS_PROMPT, Map.of("inputs", question, "outputs", text))));
    }

    private static List<ChatMessage> verdictsPrompt(List<String> passages, List<String> claims) {
        return List.of(ChatMessage.user(PromptTemplate.format(
                VERDICTS_PROMPT,
                Map.of("context", RagSupport.numbered(passages), "claims", RagSupport.numbered(claims)))));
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
     * A text that asserts nothing scores 1.0: an answer that says "I don't know" says nothing the
     * context could contradict, and a reference with no claims needs nothing retrieved.
     */
    private ScorerOutput noClaims() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("no_claims", true);
        metadata.put("claim_count", 0);
        metadata.put("judge_calls", 1);
        return ScorerOutput.of(
                Score.of(1.0), "The " + subject + " makes no claims to check.", metadata);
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
        claims.put("description", "The text's claims, each short and standalone. Empty if it makes none.");
        claims.putObject("items").put("type", "string");
        schema.putArray("required").add("claims");
        schema.put("additionalProperties", false);
        return JudgeSchemas.named(schema, "claims", "The factual claims the text makes.");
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
}
