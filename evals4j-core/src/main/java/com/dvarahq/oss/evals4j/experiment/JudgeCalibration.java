package com.dvarahq.oss.evals4j.experiment;

import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.experiment.ExperimentResult.CaseResult;
import com.dvarahq.oss.evals4j.experiment.ExperimentResult.ScoreEntry;
import com.dvarahq.oss.evals4j.result.Score;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;

/**
 * How well a judge agrees with human labels, so you know whether its scores can be trusted.
 *
 * <pre>{@code
 * JudgeCalibration report = JudgeCalibration.run(dataset, judge, "correctness");
 * report.kappa();              // agreement beyond chance, for pass/fail scores
 * report.disagreements();      // the cases to read
 * System.out.println(report.toMarkdown());
 * }</pre>
 *
 * <p>The labels come from the dataset: each {@link DatasetCase} carries them keyed by feedback key
 * (see {@link Dataset} for the file formats). A human label describes one particular answer, so the
 * answer the judge scores must be that same one: {@link #run} judges the answer stored in each case's
 * {@value #OUTPUTS} field, and {@link #of} works from an {@link ExperimentResult} you already have.
 *
 * <p><strong>Pass/fail scores</strong>, when every compared label and score is a verdict, are
 * reported as the agreement rate and Cohen's kappa, which discounts the agreement two raters would
 * reach by chance. A pass rate alone can mislead: a judge that passes 95% of cases while humans pass
 * 95% may still disagree with them on every failure. <strong>Numeric scores</strong> are reported as
 * Spearman rank correlation, with Pearson alongside.
 *
 * <p>Three rules keep the numbers honest:
 * <ul>
 *   <li><strong>Cases are matched by id</strong>, never by position, so results in any order give
 *       the same report.</li>
 *   <li><strong>An error is not a verdict.</strong> A case whose run failed, the judge's call
 *       included, is counted under {@link #errors()} and left out of every statistic; counting it as
 *       a fail would make a flaky judge look strict.</li>
 *   <li><strong>An undefined statistic says so.</strong> Kappa is undefined when chance agreement is
 *       1, which happens when the judge and the humans each give a single verdict throughout and it is
 *       the same one; a correlation is undefined when either side has no variance or there are fewer
 *       than two cases. Each comes back empty, and {@link #toMarkdown()} prints "undefined", rather
 *       than a 0 or a 1 that would read as a finding.</li>
 * </ul>
 */
public final class JudgeCalibration {

    /** The case metadata field {@link #run} reads the answer to judge from. */
    public static final String OUTPUTS = "outputs";

    /** Score differences smaller than this are rounding, not disagreement. */
    private static final double EPSILON = 1e-9;

    /**
     * A case where the judge and the human differ.
     *
     * @param judgeComment the judge's reasoning, for reading why; may be {@code null}
     */
    public record Disagreement(String id, Score human, Score judge, String judgeComment) {
        /** How far apart the two are, with a verdict as 1.0 or 0.0. */
        public double difference() {
            return Math.abs(judge.doubleValue() - human.doubleValue());
        }
    }

    /**
     * The four outcomes of a pass/fail comparison.
     *
     * @param judgeOnlyPassed the judge passed what a human failed: the costly kind, a bad answer let through
     * @param humanOnlyPassed the human passed what the judge failed
     */
    public record Confusion(int bothPassed, int bothFailed, int judgeOnlyPassed, int humanOnlyPassed) {
        public int total() {
            return bothPassed + bothFailed + judgeOnlyPassed + humanOnlyPassed;
        }
    }

    private final String key;
    private final boolean binary;
    private final int compared;
    private final int unlabelled;
    private final List<String> errors;
    private final List<String> unscored;
    private final List<Disagreement> disagreements;
    private final Confusion confusion;
    private final OptionalDouble agreement;
    private final OptionalDouble kappa;
    private final OptionalDouble spearman;
    private final OptionalDouble pearson;

    private JudgeCalibration(
            String key,
            boolean binary,
            int compared,
            int unlabelled,
            List<String> errors,
            List<String> unscored,
            List<Disagreement> disagreements,
            Confusion confusion,
            OptionalDouble agreement,
            OptionalDouble kappa,
            OptionalDouble spearman,
            OptionalDouble pearson) {
        this.key = key;
        this.binary = binary;
        this.compared = compared;
        this.unlabelled = unlabelled;
        this.errors = List.copyOf(errors);
        this.unscored = List.copyOf(unscored);
        this.disagreements = List.copyOf(disagreements);
        this.confusion = confusion;
        this.agreement = agreement;
        this.kappa = kappa;
        this.spearman = spearman;
        this.pearson = pearson;
    }

    /**
     * Judges each case's stored answer, the one its labels describe, and compares the scores with the
     * labels under {@code key}. The answer is read from the case's {@value #OUTPUTS} metadata field.
     *
     * @throws IllegalArgumentException if a labelled case has no stored answer to judge
     */
    public static JudgeCalibration run(Dataset dataset, Evaluator judge, String key) {
        Objects.requireNonNull(judge, "judge");
        Objects.requireNonNull(key, "key");
        for (DatasetCase c : dataset.cases()) {
            if (c.label(key) != null && !c.metadata().containsKey(OUTPUTS)) {
                throw new IllegalArgumentException("Case \"" + c.id() + "\" is labelled for \"" + key
                        + "\" but has no \"" + OUTPUTS + "\" field: the answer the label describes");
            }
        }
        ExperimentResult result = Experiment.builder()
                .name("calibration-" + key)
                .dataset(dataset)
                .task(c -> c.metadata().get(OUTPUTS))
                .evaluators(judge)
                .build()
                .run();
        return of(dataset, result, key);
    }

    /**
     * Compares the scores under {@code key} in {@code result} with the dataset's labels for it,
     * matching cases by id. A result case the dataset does not have is ignored.
     *
     * @throws IllegalArgumentException if {@code result} has the same case id twice
     */
    public static JudgeCalibration of(Dataset dataset, ExperimentResult result, String key) {
        Objects.requireNonNull(key, "key");
        Map<String, CaseResult> byId = new HashMap<>();
        for (CaseResult c : result.cases()) {
            if (byId.put(c.id(), c) != null) {
                throw new IllegalArgumentException("The result has case \"" + c.id() + "\" more than once");
            }
        }

        int unlabelled = 0;
        List<String> errors = new ArrayList<>();
        List<String> unscored = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        List<Score> humans = new ArrayList<>();
        List<ScoreEntry> judges = new ArrayList<>();
        for (DatasetCase c : dataset.cases()) {
            Score human = c.label(key);
            if (human == null) {
                unlabelled++;
                continue;
            }
            CaseResult scored = byId.get(c.id());
            if (scored != null && scored.failed()) {
                errors.add(c.id());
                continue;
            }
            ScoreEntry entry = scored == null ? null : scored.score(key);
            if (entry == null) {
                unscored.add(c.id());
                continue;
            }
            ids.add(c.id());
            humans.add(human);
            judges.add(entry);
        }

        boolean binary = humans.stream().allMatch(score -> score instanceof Score.Bool)
                && judges.stream().allMatch(entry -> entry.score() instanceof Score.Bool);

        List<Disagreement> disagreements = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            Disagreement d = new Disagreement(ids.get(i), humans.get(i), judges.get(i).score(), judges.get(i).comment());
            if (d.difference() > EPSILON) {
                disagreements.add(d);
            }
        }
        // The widest gaps first: those are the cases worth reading.
        disagreements.sort(Comparator.comparingDouble(Disagreement::difference).reversed());

        double[] human = humans.stream().mapToDouble(Score::doubleValue).toArray();
        double[] judge = judges.stream().mapToDouble(entry -> entry.score().doubleValue()).toArray();
        if (binary) {
            Confusion confusion = confusion(human, judge);
            return new JudgeCalibration(key, true, ids.size(), unlabelled, errors, unscored, disagreements,
                    confusion, agreement(confusion), kappa(confusion), OptionalDouble.empty(), OptionalDouble.empty());
        }
        return new JudgeCalibration(key, false, ids.size(), unlabelled, errors, unscored, disagreements,
                null, OptionalDouble.empty(), OptionalDouble.empty(),
                pearson(ranks(human), ranks(judge)), pearson(human, judge));
    }

    private static Confusion confusion(double[] human, double[] judge) {
        int bothPassed = 0;
        int bothFailed = 0;
        int judgeOnly = 0;
        int humanOnly = 0;
        for (int i = 0; i < human.length; i++) {
            boolean h = human[i] >= 1.0;
            boolean j = judge[i] >= 1.0;
            if (h && j) {
                bothPassed++;
            } else if (!h && !j) {
                bothFailed++;
            } else if (j) {
                judgeOnly++;
            } else {
                humanOnly++;
            }
        }
        return new Confusion(bothPassed, bothFailed, judgeOnly, humanOnly);
    }

    private static OptionalDouble agreement(Confusion c) {
        return c.total() == 0
                ? OptionalDouble.empty()
                : OptionalDouble.of((double) (c.bothPassed() + c.bothFailed()) / c.total());
    }

    /** Cohen's kappa: (observed − chance) / (1 − chance). Undefined when chance agreement is 1. */
    private static OptionalDouble kappa(Confusion c) {
        int n = c.total();
        if (n == 0) {
            return OptionalDouble.empty();
        }
        double observed = (double) (c.bothPassed() + c.bothFailed()) / n;
        double judgePass = (double) (c.bothPassed() + c.judgeOnlyPassed()) / n;
        double humanPass = (double) (c.bothPassed() + c.humanOnlyPassed()) / n;
        double chance = judgePass * humanPass + (1 - judgePass) * (1 - humanPass);
        if (1 - chance < EPSILON) {
            return OptionalDouble.empty();
        }
        return OptionalDouble.of((observed - chance) / (1 - chance));
    }

    /** Pearson correlation; undefined below two values or when either side is constant. */
    private static OptionalDouble pearson(double[] x, double[] y) {
        int n = x.length;
        if (n < 2) {
            return OptionalDouble.empty();
        }
        double meanX = 0;
        double meanY = 0;
        for (int i = 0; i < n; i++) {
            meanX += x[i];
            meanY += y[i];
        }
        meanX /= n;
        meanY /= n;
        double covariance = 0;
        double varianceX = 0;
        double varianceY = 0;
        for (int i = 0; i < n; i++) {
            covariance += (x[i] - meanX) * (y[i] - meanY);
            varianceX += (x[i] - meanX) * (x[i] - meanX);
            varianceY += (y[i] - meanY) * (y[i] - meanY);
        }
        if (varianceX < EPSILON || varianceY < EPSILON) {
            return OptionalDouble.empty();
        }
        return OptionalDouble.of(covariance / Math.sqrt(varianceX * varianceY));
    }

    /**
     * Ranks for Spearman's correlation, which is Pearson's on ranks. Tied values share the average of
     * the ranks they span, the usual correction; judge scores on a 1–5 scale tie constantly.
     */
    private static double[] ranks(double[] values) {
        Integer[] order = new Integer[values.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        java.util.Arrays.sort(order, Comparator.comparingDouble(i -> values[i]));
        double[] ranks = new double[values.length];
        int start = 0;
        while (start < order.length) {
            int end = start;
            while (end + 1 < order.length && Math.abs(values[order[end + 1]] - values[order[start]]) < EPSILON) {
                end++;
            }
            double rank = (start + end) / 2.0 + 1;
            for (int i = start; i <= end; i++) {
                ranks[order[i]] = rank;
            }
            start = end + 1;
        }
        return ranks;
    }

    /** The feedback key calibrated. */
    public String key() {
        return key;
    }

    /** True when every compared label and score was a pass/fail verdict. */
    public boolean binary() {
        return binary;
    }

    /** How many cases the statistics are over: labelled, scored, and not failed. */
    public int compared() {
        return compared;
    }

    /** How many dataset cases have no label for this key, and so were left out. */
    public int unlabelled() {
        return unlabelled;
    }

    /** Labelled cases whose run failed, judge errors included; left out of every statistic. */
    public List<String> errors() {
        return errors;
    }

    /** Labelled cases the result has no score for under this key, or does not have at all. */
    public List<String> unscored() {
        return unscored;
    }

    /** The cases where judge and human differ, the widest gap first. */
    public List<Disagreement> disagreements() {
        return disagreements;
    }

    /** The pass/fail breakdown, or {@code null} for numeric scores. */
    public Confusion confusion() {
        return confusion;
    }

    /** The share of cases where the verdicts match; empty for numeric scores or no cases compared. */
    public OptionalDouble agreement() {
        return agreement;
    }

    /** Cohen's kappa; empty for numeric scores, or when undefined. */
    public OptionalDouble kappa() {
        return kappa;
    }

    /** Spearman rank correlation; empty for pass/fail scores, or when undefined. */
    public OptionalDouble spearman() {
        return spearman;
    }

    /** Pearson correlation; empty for pass/fail scores, or when undefined. */
    public OptionalDouble pearson() {
        return pearson;
    }

    /** The report as Markdown, to print or save beside a run. */
    public String toMarkdown() {
        StringBuilder md = new StringBuilder();
        md.append("## Judge calibration: ").append(key).append("\n\n");
        md.append("| | |\n|---|---|\n");
        md.append("| cases compared | ").append(compared).append(" |\n");
        if (binary) {
            md.append("| agreement | ").append(percent(agreement)).append(" |\n");
            md.append("| Cohen's kappa | ").append(number(kappa)).append(" |\n");
        } else {
            md.append("| Spearman | ").append(number(spearman)).append(" |\n");
            md.append("| Pearson | ").append(number(pearson)).append(" |\n");
        }
        md.append("| disagreements | ").append(disagreements.size()).append(" |\n");
        md.append("| judge errors | ").append(errors.size()).append(" |\n");
        md.append("| unscored | ").append(unscored.size()).append(" |\n");
        md.append("| unlabelled | ").append(unlabelled).append(" |\n");
        if (binary && confusion != null && confusion.total() > 0) {
            md.append("\n| | human passed | human failed |\n|---|---|---|\n");
            md.append("| **judge passed** | ").append(confusion.bothPassed()).append(" | ")
                    .append(confusion.judgeOnlyPassed()).append(" |\n");
            md.append("| **judge failed** | ").append(confusion.humanOnlyPassed()).append(" | ")
                    .append(confusion.bothFailed()).append(" |\n");
        }
        if (!disagreements.isEmpty()) {
            md.append("\n### Disagreements\n\n| case | human | judge | judge's reasoning |\n|---|---|---|---|\n");
            for (Disagreement d : disagreements) {
                md.append("| ").append(d.id()).append(" | ").append(d.human()).append(" | ").append(d.judge())
                        .append(" | ").append(d.judgeComment() == null ? "" : cell(d.judgeComment())).append(" |\n");
            }
        }
        if (!errors.isEmpty()) {
            md.append("\nJudge errors, not counted: ").append(String.join(", ", errors)).append("\n");
        }
        return md.toString();
    }

    private static String percent(OptionalDouble value) {
        return value.isPresent() ? String.format(Locale.ROOT, "%.1f%%", value.getAsDouble() * 100) : "undefined";
    }

    private static String number(OptionalDouble value) {
        return value.isPresent() ? String.format(Locale.ROOT, "%.3f", value.getAsDouble()) : "undefined";
    }

    /** One table cell: no line breaks or pipes, which would end it early. */
    private static String cell(String text) {
        return text.replace("\r", " ").replace("\n", " ").replace("|", "\\|");
    }
}
