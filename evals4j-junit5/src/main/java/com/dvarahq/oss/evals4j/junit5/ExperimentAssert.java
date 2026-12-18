package com.dvarahq.oss.evals4j.junit5;

import com.dvarahq.oss.evals4j.experiment.ExperimentComparison;
import com.dvarahq.oss.evals4j.experiment.ExperimentResult;
import org.opentest4j.AssertionFailedError;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Fails a build when an experiment scores worse than a baseline run.
 *
 * <pre>{@code
 * ExperimentResult result = experiment.run();
 * result.writeJson(Path.of("target/experiments/current.json"));
 *
 * ExperimentAssert.assertNoRegression(Path.of("evals/baseline.json"), result, 0.05);
 * }</pre>
 *
 * <p>The baseline is a result file from an earlier run, written by {@link ExperimentResult#writeJson}
 * and kept with the code. To start one, run the experiment once and commit what it wrote; to move it
 * on, overwrite it with a run you accept.
 */
public final class ExperimentAssert {

    private ExperimentAssert() {}

    /**
     * Fails if any scorer's average, over the cases both runs scored, fell by more than {@code maxDrop}.
     *
     * <p>A missing baseline file fails too, rather than passing for want of anything to compare. The
     * path is named on purpose; if it is wrong, a pass would switch the check off unnoticed for as
     * long as nobody looked.
     */
    public static void assertNoRegression(Path baseline, ExperimentResult current, double maxDrop) {
        if (!Files.isRegularFile(baseline)) {
            throw new AssertionFailedError("No baseline experiment result at " + baseline
                    + ". Run the experiment once, write it there with ExperimentResult.writeJson, and keep the file.");
        }
        assertNoRegression(ExperimentResult.readJson(baseline), current, maxDrop);
    }

    /** As {@link #assertNoRegression(Path, ExperimentResult, double)}, against a result in memory. */
    public static void assertNoRegression(ExperimentResult baseline, ExperimentResult current, double maxDrop) {
        if (maxDrop < 0) {
            throw new IllegalArgumentException("maxDrop must not be negative, but was " + maxDrop);
        }
        ExperimentComparison comparison = ExperimentComparison.of(baseline, current);
        List<String> drops = new ArrayList<>();
        for (ExperimentComparison.KeyChange change : comparison.keys()) {
            if (-change.averageChange() > maxDrop) {
                drops.add(String.format("%s: %.3f -> %.3f, down %.3f over %d cases",
                        change.key(), change.baselineMean(), change.currentMean(),
                        -change.averageChange(), change.compared()));
            }
        }
        if (!drops.isEmpty()) {
            // The full comparison follows, because "correctness fell" is not actionable but the cases
            // that fell are.
            throw new AssertionFailedError("Experiment \"" + current.name() + "\" scored worse than \""
                    + baseline.name() + "\" by more than " + maxDrop + ":\n  "
                    + String.join("\n  ", drops) + "\n\n" + comparison.toMarkdown());
        }
    }
}
