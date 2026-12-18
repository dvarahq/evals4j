package com.dvarahq.oss.evals4j.online;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;

import java.util.List;
import java.util.Objects;

/**
 * One call scored in the background, as handed to the result callback.
 *
 * @param request the call as it was submitted
 * @param results every evaluator's results, in the order the evaluators were given
 * @param usage the judge tokens the results report, or {@code null} when none reports any. Results
 *     without usage add nothing, so this can be less than the call cost when some judges are silent
 */
public record ScoredCall(EvalRequest request, List<EvaluatorResult> results, JudgeUsage usage) {

    public ScoredCall {
        Objects.requireNonNull(request, "request");
        results = List.copyOf(results);
    }
}
