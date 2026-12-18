package com.dvarahq.oss.evals4j.experiment;

import com.dvarahq.oss.evals4j.experiment.ExperimentResult.CaseResult;
import com.dvarahq.oss.evals4j.experiment.ExperimentResult.ScoreEntry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Two runs of the same dataset, case by case: which scores went up, which went down, and the average
 * change per scorer.
 *
 * <pre>{@code
 * ExperimentComparison diff = ExperimentComparison.of(
 *         ExperimentResult.readJson(Path.of("baseline.json")), result);
 * diff.regressed();            // the cases that got worse, worst first
 * diff.keys();                 // average change per scorer
 * System.out.println(diff.toMarkdown());
 * }</pre>
 *
 * <p><strong>Cases are matched by id.</strong> A case in only one run is listed under
 * {@link #onlyInBaseline()} or {@link #onlyInCurrent()} and not compared, and so is a case that
 * failed in either run, under {@link #failed()}. The averages are over the cases compared, so adding
 * or dropping cases between runs moves no average: a change in the dataset is not a change in the
 * application.
 */
public final class ExperimentComparison {

    /** Score differences smaller than this are rounding, not change. */
    private static final double EPSILON = 1e-9;

    /** One scorer's score on one case, before and after. */
    public record CaseChange(String id, String key, double before, double after) {
        public double delta() {
            return after - before;
        }
    }

    /**
     * One scorer across the cases both runs scored with it.
     *
     * @param compared how many cases the means are over
     */
    public record KeyChange(String key, int compared, double baselineMean, double currentMean) {
        /** The mean of the per-case changes, which is the change in mean over the compared cases. */
        public double averageChange() {
            return currentMean - baselineMean;
        }
    }

    private final String baselineName;
    private final String currentName;
    private final List<KeyChange> keys;
    private final List<CaseChange> improved;
    private final List<CaseChange> regressed;
    private final List<String> onlyInBaseline;
    private final List<String> onlyInCurrent;
    private final List<String> failed;

    private ExperimentComparison(
            String baselineName,
            String currentName,
            List<KeyChange> keys,
            List<CaseChange> improved,
            List<CaseChange> regressed,
            List<String> onlyInBaseline,
            List<String> onlyInCurrent,
            List<String> failed) {
        this.baselineName = baselineName;
        this.currentName = currentName;
        this.keys = List.copyOf(keys);
        this.improved = List.copyOf(improved);
        this.regressed = List.copyOf(regressed);
        this.onlyInBaseline = List.copyOf(onlyInBaseline);
        this.onlyInCurrent = List.copyOf(onlyInCurrent);
        this.failed = List.copyOf(failed);
    }

    public static ExperimentComparison of(ExperimentResult baseline, ExperimentResult current) {
        Map<String, CaseResult> before = byId(baseline);
        Map<String, CaseResult> after = byId(current);

        List<String> onlyInBaseline = new ArrayList<>();
        before.keySet().forEach(id -> {
            if (!after.containsKey(id)) {
                onlyInBaseline.add(id);
            }
        });

        List<String> onlyInCurrent = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        List<CaseChange> improved = new ArrayList<>();
        List<CaseChange> regressed = new ArrayList<>();
        // key -> {sum before, sum after, count}, in the order the current run first scored each key.
        Map<String, double[]> sums = new LinkedHashMap<>();

        for (CaseResult now : after.values()) {
            CaseResult then = before.get(now.id());
            if (then == null) {
                onlyInCurrent.add(now.id());
                continue;
            }
            if (then.failed() || now.failed()) {
                failed.add(now.id());
                continue;
            }
            for (ScoreEntry entry : now.scores()) {
                ScoreEntry old = then.score(entry.key());
                if (old == null) {
                    // A scorer added since the baseline has nothing to compare against.
                    continue;
                }
                CaseChange change = new CaseChange(
                        now.id(), entry.key(), old.score().doubleValue(), entry.score().doubleValue());
                if (change.delta() > EPSILON) {
                    improved.add(change);
                } else if (change.delta() < -EPSILON) {
                    regressed.add(change);
                }
                double[] sum = sums.computeIfAbsent(entry.key(), key -> new double[3]);
                sum[0] += change.before();
                sum[1] += change.after();
                sum[2]++;
            }
        }

        List<KeyChange> keys = new ArrayList<>();
        sums.forEach((key, sum) ->
                keys.add(new KeyChange(key, (int) sum[2], sum[0] / sum[2], sum[1] / sum[2])));
        // Biggest change first: the case a reader should look at is at the top.
        improved.sort(Comparator.comparingDouble(CaseChange::delta).reversed());
        regressed.sort(Comparator.comparingDouble(CaseChange::delta));

        return new ExperimentComparison(baseline.name(), current.name(),
                keys, improved, regressed, onlyInBaseline, onlyInCurrent, failed);
    }

    private static Map<String, CaseResult> byId(ExperimentResult result) {
        Map<String, CaseResult> byId = new LinkedHashMap<>();
        for (CaseResult c : result.cases()) {
            if (byId.putIfAbsent(c.id(), c) != null) {
                // Dataset forbids this, but a result file can be edited by hand.
                throw new IllegalArgumentException(
                        "Experiment \"" + result.name() + "\" has case id \"" + c.id() + "\" more than once");
            }
        }
        return byId;
    }

    /** The average change per scorer, over the cases both runs scored with it. */
    public List<KeyChange> keys() {
        return keys;
    }

    /** The change for one scorer, or {@code null} if no case was compared under it. */
    public KeyChange key(String key) {
        return keys.stream().filter(change -> change.key().equals(key)).findFirst().orElse(null);
    }

    /** Scores that went up, largest rise first. */
    public List<CaseChange> improved() {
        return improved;
    }

    /** Scores that went down, largest fall first. */
    public List<CaseChange> regressed() {
        return regressed;
    }

    public List<String> onlyInBaseline() {
        return onlyInBaseline;
    }

    public List<String> onlyInCurrent() {
        return onlyInCurrent;
    }

    /** Cases in both runs that failed in at least one, and so were not compared. */
    public List<String> failed() {
        return failed;
    }

    /** A summary for a CI log or a pull request comment. */
    public String toMarkdown() {
        StringBuilder md = new StringBuilder()
                .append("# ").append(currentName).append(" vs. ").append(baselineName).append("\n\n")
                .append("| scorer | cases | baseline | current | change |\n|---|---|---|---|---|\n");
        for (KeyChange change : keys) {
            md.append("| ").append(change.key())
                    .append(" | ").append(change.compared())
                    .append(" | ").append(String.format("%.3f", change.baselineMean()))
                    .append(" | ").append(String.format("%.3f", change.currentMean()))
                    .append(" | ").append(String.format("%+.3f", change.averageChange()))
                    .append(" |\n");
        }
        appendChanges(md, "Regressed", regressed);
        appendChanges(md, "Improved", improved);
        appendIds(md, "Failed in either run, not compared", failed);
        appendIds(md, "Only in " + baselineName, onlyInBaseline);
        appendIds(md, "Only in " + currentName, onlyInCurrent);
        return md.toString();
    }

    private static void appendChanges(StringBuilder md, String title, List<CaseChange> changes) {
        if (changes.isEmpty()) {
            return;
        }
        md.append("\n## ").append(title).append(" (").append(changes.size()).append(")\n\n");
        for (CaseChange change : changes) {
            md.append("- `").append(change.id()).append("` ").append(change.key()).append(": ")
                    .append(String.format("%.3f → %.3f", change.before(), change.after())).append('\n');
        }
    }

    private static void appendIds(StringBuilder md, String title, List<String> ids) {
        if (ids.isEmpty()) {
            return;
        }
        md.append("\n## ").append(title).append(" (").append(ids.size()).append(")\n\n");
        ids.forEach(id -> md.append("- `").append(id).append("`\n"));
    }
}
