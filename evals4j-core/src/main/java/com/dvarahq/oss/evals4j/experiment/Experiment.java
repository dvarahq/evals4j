package com.dvarahq.oss.evals4j.experiment;

import com.dvarahq.oss.evals4j.EvalScope;
import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Runs an application over a {@link Dataset} and scores every answer with the same evaluators.
 *
 * <pre>{@code
 * ExperimentResult result = Experiment.builder()
 *         .name("prompt-v2")
 *         .dataset(Dataset.fromJsonLines(Path.of("evals/capitals.jsonl")))
 *         .task(c -> assistant.answer((String) c.inputs()))
 *         .evaluators(correctness, conciseness)
 *         .concurrency(8)
 *         .build()
 *         .run();
 *
 * result.writeJson(Path.of("target/experiments/prompt-v2.json"));
 * }</pre>
 *
 * <p>Cases run in parallel, up to {@link Builder#concurrency}; each case calls the task, then every
 * evaluator in turn on the task's answer. Results come back in dataset order, whatever order the
 * cases finished in, so two runs of the same dataset line up row for row.
 *
 * <p><strong>A case that fails does not stop the run.</strong> When the task or any evaluator throws,
 * the case is recorded with the error and no scores, and the others carry on: one flaky call in a
 * run of five hundred should cost one row, not the run. {@link ExperimentResult#failedCount()} counts
 * them, and they are left out of the means rather than scored as zero.
 *
 * <p>An {@link EvalScope} open on the calling thread is carried onto the worker threads, so an
 * ambient tracer sees the experiment's evaluations as it would see them run inline.
 */
public final class Experiment {

    /** How many cases run at once when {@link Builder#concurrency} is not set. */
    public static final int DEFAULT_CONCURRENCY = 4;

    private final String name;
    private final Dataset dataset;
    private final Function<DatasetCase, Object> task;
    private final List<Evaluator> evaluators;
    private final int concurrency;

    private Experiment(Builder builder) {
        this.name = Objects.requireNonNull(builder.name, "An experiment needs a name — call .name(...)");
        this.dataset = Objects.requireNonNull(builder.dataset, "An experiment needs a dataset — call .dataset(...)");
        this.task = Objects.requireNonNull(builder.task, "An experiment needs a task — call .task(...)");
        if (builder.evaluators.isEmpty()) {
            throw new IllegalArgumentException("An experiment needs at least one evaluator — call .evaluators(...)");
        }
        this.evaluators = List.copyOf(builder.evaluators);
        this.concurrency = builder.concurrency;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Runs every case and returns once all have finished.
     *
     * @throws IllegalStateException if the calling thread is interrupted while waiting; cases still
     *     running are cancelled
     */
    public ExperimentResult run() {
        Instant startedAt = Instant.now();
        ExecutorService pool = Executors.newFixedThreadPool(
                Math.min(concurrency, Math.max(1, dataset.size())), threads(name));
        try {
            List<Future<ExperimentResult.CaseResult>> futures = new ArrayList<>(dataset.size());
            for (DatasetCase c : dataset.cases()) {
                // Captured here, on the calling thread, where the scope is open. Calling capturing()
                // inside the submitted lambda would capture the worker's scope, which is empty.
                Supplier<ExperimentResult.CaseResult> work = EvalScope.capturing(() -> runCase(c));
                futures.add(pool.submit(work::get));
            }
            List<ExperimentResult.CaseResult> results = new ArrayList<>(futures.size());
            for (Future<ExperimentResult.CaseResult> future : futures) {
                results.add(future.get());
            }
            return new ExperimentResult(name, startedAt, results);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Experiment \"" + name + "\" was interrupted", e);
        } catch (ExecutionException e) {
            // runCase records every RuntimeException as a failed case, so only an Error gets here.
            throw new IllegalStateException("Experiment \"" + name + "\" failed", e.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    private ExperimentResult.CaseResult runCase(DatasetCase c) {
        long start = System.nanoTime();
        Object output = null;
        try {
            output = task.apply(c);
            List<ExperimentResult.ScoreEntry> scores = new ArrayList<>();
            Set<String> keys = new HashSet<>();
            for (Evaluator evaluator : evaluators) {
                for (EvaluatorResult result : evaluator.evaluateAll(c.toRequest(output))) {
                    if (!keys.add(result.key())) {
                        // A comparison matches scores by case and key; two under one key would make
                        // it pick one silently.
                        throw new IllegalStateException(
                                "Two scores under the key \"" + result.key() + "\"; give one evaluator another feedbackKey");
                    }
                    scores.add(new ExperimentResult.ScoreEntry(
                            result.key(), result.score(), result.comment(), JudgeUsage.of(result)));
                }
            }
            return new ExperimentResult.CaseResult(c.id(), output, scores, null, elapsedMillis(start));
        } catch (RuntimeException e) {
            String error = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            return new ExperimentResult.CaseResult(c.id(), output, List.of(), error, elapsedMillis(start));
        }
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /** Daemon threads, so a run abandoned by an interrupt cannot keep the JVM alive. */
    private static ThreadFactory threads(String name) {
        AtomicInteger count = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, "evals4j-experiment-" + name + "-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    /** Builder for {@link Experiment}. */
    public static final class Builder {
        private String name;
        private Dataset dataset;
        private Function<DatasetCase, Object> task;
        private final List<Evaluator> evaluators = new ArrayList<>();
        private int concurrency = DEFAULT_CONCURRENCY;

        /** Names the run; it is written into the result file. */
        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder dataset(Dataset dataset) {
            this.dataset = dataset;
            return this;
        }

        /** Calls the application for one case and returns its answer, which the evaluators score. */
        public Builder task(Function<DatasetCase, Object> task) {
            this.task = task;
            return this;
        }

        public Builder evaluators(Evaluator... evaluators) {
            return evaluators(List.of(evaluators));
        }

        public Builder evaluators(List<Evaluator> evaluators) {
            this.evaluators.addAll(evaluators);
            return this;
        }

        /** The most cases running at once. Defaults to {@value Experiment#DEFAULT_CONCURRENCY}. */
        public Builder concurrency(int concurrency) {
            if (concurrency < 1) {
                throw new IllegalArgumentException("concurrency must be at least 1, but was " + concurrency);
            }
            this.concurrency = concurrency;
            return this;
        }

        public Experiment build() {
            return new Experiment(this);
        }
    }
}
