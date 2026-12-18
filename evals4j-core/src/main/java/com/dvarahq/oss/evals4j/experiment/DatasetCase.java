package com.dvarahq.oss.evals4j.experiment;

import com.dvarahq.oss.evals4j.EvalRequest;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One case in a {@link Dataset}: what to ask the application, and what a scorer may compare its
 * answer against.
 *
 * @param id identifies the case across runs; {@link ExperimentComparison} matches cases by it
 * @param inputs what the application is asked; may be {@code null}
 * @param referenceOutputs the expected answer, for scorers that need one; may be {@code null}
 * @param context retrieved passages, for the RAG scorers; may be {@code null}
 * @param metadata anything else the dataset carried, such as a tag or a difficulty; never {@code null}
 */
public record DatasetCase(
        String id, Object inputs, Object referenceOutputs, Object context, Map<String, Object> metadata) {

    public DatasetCase {
        Objects.requireNonNull(id, "id");
        if (id.isBlank()) {
            throw new IllegalArgumentException("A dataset case needs a non-blank id");
        }
        // Not Map.copyOf: metadata values read from a file may be null, which it rejects.
        metadata = metadata == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    public static DatasetCase of(String id, Object inputs) {
        return new DatasetCase(id, inputs, null, null, null);
    }

    public static DatasetCase of(String id, Object inputs, Object referenceOutputs) {
        return new DatasetCase(id, inputs, referenceOutputs, null, null);
    }

    /**
     * The request a scorer sees for this case once the application has answered: the case's inputs,
     * reference and context, with {@code outputs} as the answer. Context goes in as the
     * {@code context} variable, which is where the RAG prompts and evaluators read it.
     */
    public EvalRequest toRequest(Object outputs) {
        EvalRequest.Builder builder = EvalRequest.builder()
                .inputs(inputs)
                .outputs(outputs)
                .referenceOutputs(referenceOutputs);
        if (context != null) {
            builder.variable("context", context);
        }
        return builder.build();
    }
}
