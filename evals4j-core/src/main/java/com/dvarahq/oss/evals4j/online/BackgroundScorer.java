package com.dvarahq.oss.evals4j.online;

import com.dvarahq.oss.evals4j.EvalRequest;
import com.dvarahq.oss.evals4j.EvalScope;
import com.dvarahq.oss.evals4j.Evaluator;
import com.dvarahq.oss.evals4j.result.EvaluatorResult;
import com.dvarahq.oss.evals4j.spi.JudgeUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * Scores a sample of live calls in the background, so scoring never slows a user call down or
 * spends more than its budget.
 *
 * <pre>{@code
 * BackgroundScorer scorer = BackgroundScorer.builder()
 *         .evaluator(conciseness)
 *         .sampleRate(0.05)
 *         .concurrency(4)
 *         .tokenBudgetPerHour(200_000)
 *         .onResult(call -> metrics.record(call.results()))
 *         .build();
 *
 * scorer.submit(EvalRequest.of(question, answer));   // returns at once
 * }</pre>
 *
 * <p><strong>{@link #submit} never blocks.</strong> It samples, checks the budget and offers the call
 * to a bounded queue; a full queue drops the call rather than waiting, and a closed runner refuses it.
 * Every outcome is counted in {@link #metrics()}.
 *
 * <p><strong>The budget counts what results report.</strong> Each result's
 * {@link JudgeUsage#of(EvaluatorResult) judge usage} is charged to the current period, and once the
 * period's tokens are spent sampling pauses until the next one. Calls already queued still run, so a
 * period can end slightly over budget. An evaluator that reports no usage cannot be charged;
 * {@link BackgroundScorerMetrics#resultsWithoutUsage()} counts those results so the gap is visible.
 *
 * <p>Close the runner to stop it: queued calls are given {@link Builder#shutdownTimeout} to finish.
 */
public final class BackgroundScorer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(BackgroundScorer.class);
    private static final AtomicInteger RUNNERS = new AtomicInteger();

    private final List<Evaluator> evaluators;
    private final double sampleRate;
    private final long tokenBudget;
    private final long periodMillis;
    private final Consumer<ScoredCall> onResult;
    private final BiConsumer<EvalRequest, Throwable> onError;
    private final Duration shutdownTimeout;
    private final Clock clock;
    private final DoubleSupplier random;
    private final ThreadPoolExecutor pool;

    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong sampled = new AtomicLong();
    private final AtomicLong queued = new AtomicLong();
    private final AtomicLong skippedForBudget = new AtomicLong();
    private final AtomicLong droppedQueueFull = new AtomicLong();
    private final AtomicLong rejectedStopped = new AtomicLong();
    private final AtomicLong scored = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong inputTokens = new AtomicLong();
    private final AtomicLong outputTokens = new AtomicLong();
    private final AtomicLong resultsWithoutUsage = new AtomicLong();

    // Guarded by budgetLock. Held only for arithmetic, so submit never waits on anything slow.
    private final Object budgetLock = new Object();
    private final long startMillis;
    private long period;
    private long periodTokens;

    private volatile boolean stopped;

    private BackgroundScorer(Builder builder) {
        this.evaluators = List.copyOf(builder.evaluators);
        this.sampleRate = builder.sampleRate;
        this.tokenBudget = builder.tokenBudget;
        this.periodMillis = builder.period.toMillis();
        this.onResult = builder.onResult;
        this.onError = builder.onError;
        this.shutdownTimeout = builder.shutdownTimeout;
        this.clock = builder.clock;
        this.random = builder.random;
        this.startMillis = clock.millis();

        int runner = RUNNERS.incrementAndGet();
        AtomicInteger threads = new AtomicInteger();
        // A fixed pool over a bounded queue: concurrency caps the judge calls in flight, and the
        // default AbortPolicy turns a full queue into an exception submit can count, not a wait.
        this.pool = new ThreadPoolExecutor(
                builder.concurrency, builder.concurrency, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(builder.queueCapacity),
                task -> {
                    Thread thread = new Thread(
                            task, "evals4j-background-" + runner + "-" + threads.incrementAndGet());
                    // Daemon so a runner the application forgot to close never keeps the JVM up.
                    thread.setDaemon(true);
                    return thread;
                });
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Submits a call for scoring. Returns at once, whatever happens to it. */
    public Submission submit(EvalRequest request) {
        Objects.requireNonNull(request, "request");
        submitted.incrementAndGet();
        if (stopped) {
            rejectedStopped.incrementAndGet();
            return Submission.STOPPED;
        }
        if (sampleRate < 1.0 && random.getAsDouble() >= sampleRate) {
            return Submission.NOT_SAMPLED;
        }
        sampled.incrementAndGet();
        if (budgetSpent()) {
            skippedForBudget.incrementAndGet();
            return Submission.BUDGET_SPENT;
        }
        // Captured here, on the submitting thread: a scope looked up on a worker would be empty.
        Supplier<Void> work = EvalScope.capturing(() -> {
            score(request);
            return null;
        });
        try {
            pool.execute(work::get);
        } catch (RejectedExecutionException rejected) {
            // A shutdown pool rejects too; only a running one means the queue was full.
            if (pool.isShutdown()) {
                rejectedStopped.incrementAndGet();
                return Submission.STOPPED;
            }
            droppedQueueFull.incrementAndGet();
            return Submission.QUEUE_FULL;
        }
        queued.incrementAndGet();
        return Submission.QUEUED;
    }

    /** Submits a call by its input and output. */
    public Submission submit(Object inputs, Object outputs) {
        return submit(EvalRequest.of(inputs, outputs));
    }

    /** What the runner has done so far. */
    public BackgroundScorerMetrics metrics() {
        return new BackgroundScorerMetrics(
                submitted.get(), sampled.get(), queued.get(), skippedForBudget.get(),
                droppedQueueFull.get(), rejectedStopped.get(), scored.get(), failed.get(),
                inputTokens.get(), outputTokens.get(), resultsWithoutUsage.get(), budgetSpent());
    }

    /**
     * Stops taking calls and waits up to the shutdown timeout for queued ones to finish; any still
     * running after that are interrupted.
     */
    @Override
    public void close() {
        stopped = true;
        pool.shutdown();
        try {
            if (!pool.awaitTermination(shutdownTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                List<Runnable> abandoned = pool.shutdownNow();
                log.warn("Background scorer closed with {} call(s) unscored after {}",
                        abandoned.size(), shutdownTimeout);
            }
        } catch (InterruptedException interrupted) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void score(EvalRequest request) {
        List<EvaluatorResult> results = new ArrayList<>();
        try {
            for (Evaluator evaluator : evaluators) {
                results.addAll(evaluator.evaluateAll(request));
            }
        } catch (RuntimeException e) {
            // What the finished evaluators spent was still spent, so it is charged either way.
            charge(results);
            try {
                onError.accept(request, e);
            } catch (RuntimeException callbackFailure) {
                log.warn("Background scorer error callback threw", callbackFailure);
            }
            // Counted after the callback, so a caller watching the metrics sees a call as done only
            // once the application has been told about it.
            failed.incrementAndGet();
            return;
        }
        JudgeUsage usage = charge(results);
        try {
            onResult.accept(new ScoredCall(request, results, usage));
        } catch (RuntimeException callbackFailure) {
            // The call was scored; a broken callback is the application's to fix, not a scoring failure.
            log.warn("Background scorer result callback threw", callbackFailure);
        }
        scored.incrementAndGet();
    }

    /** Charges what the results report to the budget, and returns their total, or null if none report. */
    private JudgeUsage charge(List<EvaluatorResult> results) {
        JudgeUsage total = null;
        for (EvaluatorResult result : results) {
            JudgeUsage usage = JudgeUsage.of(result);
            if (usage == null) {
                resultsWithoutUsage.incrementAndGet();
            } else {
                total = total == null ? usage : total.plus(usage);
            }
        }
        if (total != null) {
            inputTokens.addAndGet(total.inputTokens());
            outputTokens.addAndGet(total.outputTokens());
            synchronized (budgetLock) {
                rollPeriod();
                periodTokens += total.totalTokens();
            }
        }
        return total;
    }

    private boolean budgetSpent() {
        if (tokenBudget <= 0) {
            return false;
        }
        synchronized (budgetLock) {
            rollPeriod();
            return periodTokens >= tokenBudget;
        }
    }

    // Periods are fixed windows counted from construction, so a pause always ends at a known time.
    private void rollPeriod() {
        long current = Math.max(0, clock.millis() - startMillis) / periodMillis;
        if (current != period) {
            period = current;
            periodTokens = 0;
        }
    }

    public static final class Builder {

        private final List<Evaluator> evaluators = new ArrayList<>();
        private double sampleRate = 1.0;
        private int queueCapacity = 1_000;
        private int concurrency = 4;
        private long tokenBudget;
        private Duration period = Duration.ofHours(1);
        private Consumer<ScoredCall> onResult;
        private BiConsumer<EvalRequest, Throwable> onError =
                (request, error) -> log.warn("Background scoring failed", error);
        private Duration shutdownTimeout = Duration.ofSeconds(30);
        private Clock clock = Clock.systemUTC();
        private DoubleSupplier random = () -> ThreadLocalRandom.current().nextDouble();

        private Builder() {}

        /** Adds an evaluator to run on every sampled call. */
        public Builder evaluator(Evaluator evaluator) {
            evaluators.add(Objects.requireNonNull(evaluator, "evaluator"));
            return this;
        }

        public Builder evaluators(List<? extends Evaluator> evaluators) {
            evaluators.forEach(this::evaluator);
            return this;
        }

        /** The share of submitted calls to score, from 0 to 1. Defaults to 1, every call. */
        public Builder sampleRate(double sampleRate) {
            if (!(sampleRate >= 0.0 && sampleRate <= 1.0)) {
                throw new IllegalArgumentException("sampleRate must be between 0 and 1, was " + sampleRate);
            }
            this.sampleRate = sampleRate;
            return this;
        }

        /** How many sampled calls may wait for a worker before new ones are dropped. Defaults to 1000. */
        public Builder queueCapacity(int queueCapacity) {
            if (queueCapacity < 1) {
                throw new IllegalArgumentException("queueCapacity must be at least 1, was " + queueCapacity);
            }
            this.queueCapacity = queueCapacity;
            return this;
        }

        /** How many calls are scored at once, which caps the judge calls in flight. Defaults to 4. */
        public Builder concurrency(int concurrency) {
            if (concurrency < 1) {
                throw new IllegalArgumentException("concurrency must be at least 1, was " + concurrency);
            }
            this.concurrency = concurrency;
            return this;
        }

        /** Pauses sampling once this many judge tokens are spent in a period. No budget by default. */
        public Builder tokenBudget(long tokens, Duration period) {
            if (tokens < 1) {
                throw new IllegalArgumentException("tokenBudget must be at least 1, was " + tokens);
            }
            Objects.requireNonNull(period, "period");
            if (period.toMillis() < 1) {
                throw new IllegalArgumentException("period must be at least a millisecond, was " + period);
            }
            this.tokenBudget = tokens;
            this.period = period;
            return this;
        }

        public Builder tokenBudgetPerHour(long tokens) {
            return tokenBudget(tokens, Duration.ofHours(1));
        }

        /** Receives each scored call, on a worker thread. Required. */
        public Builder onResult(Consumer<ScoredCall> onResult) {
            this.onResult = Objects.requireNonNull(onResult, "onResult");
            return this;
        }

        /** Receives each call an evaluator threw on, on a worker thread. Defaults to logging a warning. */
        public Builder onError(BiConsumer<EvalRequest, Throwable> onError) {
            this.onError = Objects.requireNonNull(onError, "onError");
            return this;
        }

        /** How long {@link BackgroundScorer#close} waits for queued calls. Defaults to 30 seconds. */
        public Builder shutdownTimeout(Duration shutdownTimeout) {
            this.shutdownTimeout = Objects.requireNonNull(shutdownTimeout, "shutdownTimeout");
            return this;
        }

        Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        Builder random(DoubleSupplier random) {
            this.random = Objects.requireNonNull(random, "random");
            return this;
        }

        public BackgroundScorer build() {
            if (evaluators.isEmpty()) {
                throw new IllegalStateException("A background scorer needs at least one evaluator");
            }
            if (onResult == null) {
                throw new IllegalStateException("A background scorer needs an onResult callback");
            }
            return new BackgroundScorer(this);
        }
    }
}
