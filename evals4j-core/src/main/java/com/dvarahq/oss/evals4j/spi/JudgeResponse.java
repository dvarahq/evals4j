package com.dvarahq.oss.evals4j.spi;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Objects;

/**
 * A judge's parsed response together with what the call cost.
 *
 * @param json the response, parsed as JSON conforming to the requested schema
 * @param usage the tokens the call used, or {@code null} when the adapter cannot tell
 */
public record JudgeResponse(JsonNode json, JudgeUsage usage) {

    public JudgeResponse {
        Objects.requireNonNull(json, "json");
    }

    /** A response whose cost is unknown. */
    public static JudgeResponse of(JsonNode json) {
        return new JudgeResponse(json, null);
    }
}
