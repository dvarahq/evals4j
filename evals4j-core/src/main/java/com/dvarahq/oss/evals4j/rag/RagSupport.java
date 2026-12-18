package com.dvarahq.oss.evals4j.rag;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.ScorerOutput;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import com.dvarahq.oss.evals4j.prompt.PromptTemplate;
import com.dvarahq.oss.evals4j.prompt.PromptValues;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What the RAG evaluators share in reading a request and preparing a prompt. */
final class RagSupport {

    /** The request variable holding the retrieved passages. */
    static final String CONTEXT_VARIABLE = "context";

    /** Shown for {@code {inputs}} when no question was given; the question only helps resolve references. */
    static final String NO_QUESTION = "(no question given)";

    private RagSupport() {}

    /** The question, or {@link #NO_QUESTION}. */
    static String question(EvalRequest request) {
        return request.inputs() == null ? NO_QUESTION : PromptValues.stringify(request.inputs());
    }

    /**
     * The retrieved passages, in rank order.
     *
     * <p>A collection is one passage per element, so a verdict can name the passage that decided it;
     * anything else is a single passage. Blank passages are dropped — they can decide nothing, and
     * numbering them would shift every passage number after them.
     *
     * @throws PromptTemplate.MissingPromptVariableException if the request has no {@code context}
     */
    static List<String> passages(EvalRequest request) {
        if (!request.variables().containsKey(CONTEXT_VARIABLE)) {
            throw new PromptTemplate.MissingPromptVariableException(CONTEXT_VARIABLE);
        }
        Object context = request.variables().get(CONTEXT_VARIABLE);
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

    /** Numbered from 1, which is what the judge cites and what the metadata reports. */
    static String numbered(List<String> items) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                text.append("\n\n");
            }
            text.append('[').append(i + 1).append("] ").append(items.get(i));
        }
        return text.toString();
    }

    /**
     * Loads one of evals4j's own RAG prompts. They sit in {@code rag/} rather than {@code prompt/}
     * because they are not upstream text and are not covered by the prompt checksums.
     */
    /** Records the judge calls' usage on the output; unknown usage records nothing, never zero. */
    static ScorerOutput withUsage(ScorerOutput output, JudgeUsage usage) {
        if (usage == null) {
            return output;
        }
        // The RAG evaluators score one key each, so their outputs are always Single.
        ScorerOutput.Single single = (ScorerOutput.Single) output;
        Map<String, Object> metadata = new LinkedHashMap<>(single.metadata());
        metadata.put(JudgeUsage.METADATA_KEY, usage);
        return new ScorerOutput.Single(single.score(), single.comment(), metadata, single.sourceRunId());
    }

    static String loadPrompt(String name) {
        String path = "/com/dvarahq/oss/evals4j/rag/" + name;
        try (InputStream in = RagSupport.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Missing prompt resource on the classpath: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read prompt resource: " + path, e);
        }
    }
}
