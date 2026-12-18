package com.dvarahq.oss.evals4j.code;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.ScorerOutput;
import com.dvarahq.oss.evals4j.ScorerRunner;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.result.Score;
import com.dvarahq.oss.evals4j.spi.EvalTracer;

import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.function.Function;

/**
 * Extracts code from a model's output and hands it to a checker.
 *
 * <p>The scaffolding shared by {@link JavacEvaluator}, {@link CliCheckEvaluator} and
 * {@link ExecutionEvaluator}: extract, then score, with a failed extraction reported as a failure
 * carrying {@link #EXTRACTION_FAILED} metadata rather than an exception — a model that answered in
 * prose is a result, not an error.
 */
public final class CodeEvaluator implements Evaluator {

    /** Metadata flag set when no code could be extracted. */
    public static final String EXTRACTION_FAILED = "code_extraction_failed";

    static final String NO_CODE_COMMENT = "No code could be extracted from the output.";

    private final String runName;
    private final String feedbackKey;
    private final Function<String, ScorerOutput> checker;
    private final CodeExtractor extractor;
    private final EvalTracer tracer;

    CodeEvaluator(
            String runName,
            String feedbackKey,
            Function<String, ScorerOutput> checker,
            CodeExtractor extractor,
            EvalTracer tracer) {
        this.runName = runName;
        this.feedbackKey = feedbackKey;
        this.checker = checker;
        this.extractor = extractor;
        // Null when unset so ScorerRunner can fall back to an open EvalScope.
        this.tracer = tracer;
    }

    /** Wraps any code checker with the extraction step. */
    public static CodeEvaluator of(
            String runName, String feedbackKey, CodeExtractor extractor, Function<String, ScorerOutput> checker) {
        return new CodeEvaluator(runName, feedbackKey, checker, extractor, null);
    }

    @Override
    public List<EvaluatorResult> evaluateAll(EvalRequest request) {
        return ScorerRunner.run(runName, feedbackKey, this::score, request, tracer);
    }

    private ScorerOutput score(EvalRequest request) {
        CodeExtractor.Extraction extraction = extractor.extractWithUsage(request.outputs());
        ScorerOutput output = extraction.code() == null ? extractionFailed() : checker.apply(extraction.code());
        // The checker itself calls no judge, so an LLM extraction is the evaluation's whole token cost.
        return extraction.usage() == null ? output : withUsage(output, extraction.usage());
    }

    private static ScorerOutput withUsage(ScorerOutput output, JudgeUsage usage) {
        if (output instanceof ScorerOutput.Single single) {
            return withUsage(single, usage);
        }
        Map<String, List<ScorerOutput.Single>> byKey = new LinkedHashMap<>();
        ((ScorerOutput.Keyed) output).byKey().forEach((key, singles) ->
                byKey.put(key, singles.stream().map(single -> withUsage(single, usage)).toList()));
        return new ScorerOutput.Keyed(byKey);
    }

    private static ScorerOutput.Single withUsage(ScorerOutput.Single single, JudgeUsage usage) {
        Map<String, Object> metadata = new LinkedHashMap<>(single.metadata());
        metadata.put(JudgeUsage.METADATA_KEY, usage);
        return new ScorerOutput.Single(single.score(), single.comment(), metadata, single.sourceRunId());
    }

    static ScorerOutput.Single extractionFailed() {
        return new ScorerOutput.Single(
                Score.of(false), NO_CODE_COMMENT, Map.of(EXTRACTION_FAILED, true), null);
    }
}
