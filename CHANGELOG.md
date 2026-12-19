# Changelog

Notable changes per release. Versions are evals4j's own; the OpenEvals version it ports is recorded
in [PARITY.md](PARITY.md).

## 0.6.0 — 2026-12-19

Back in step with upstream, plus ways to trust and trace a judge. The port now matches OpenEvals
Python 0.2.5: four prompts are reworded and several JSON-match and trajectory edge cases score
differently, so re-baseline before comparing against 0.5.0 runs. New are a panel of judges that
votes, calibration of a judge against human labels, and a new `evals4j-opentelemetry` module that
records each score on the scored call's OpenTelemetry trace.

### Changed

- **Caught up with OpenEvals Python 0.2.1 to 0.2.5** (upstream commit `3bac6a5`).
  ([#29](https://github.com/dvarahq/evals4j/issues/29)) Scores can change, so this is worth
  re-baselining against:
  - `PERCEIVED_ERROR_PROMPT`, `HALLUCINATION_PROMPT`, `TOXICITY_PROMPT` and `PII_LEAKAGE_PROMPT` now
    say what `true` means, and the boolean score description tells the judge that `true` means yes
    for a yes/no question. Upstream made these after judges flipped the polarity of detection prompts.
  - JSON match: an empty `{}` record with no partner now scores 0 in every list mode instead of being
    ignored, and `SAME_ELEMENTS` matches reordered records that a greedy pairing used to mismatch.
  - Trajectory match: a key-based override (`overrideOnKeys`) no longer matches when a path is
    missing from both calls, and custom `ToolArgsMatcher`s always receive the model's arguments
    first. In `SUBSET` and `UNORDERED` modes they used to receive them reversed, which also affected
    the asymmetric built-in `SUBSET` and `SUPERSET` argument modes.

### Added

- **`PanelEvaluator`**, several judges of one criterion combined into one score: a majority vote
  for pass/fail, the mean for numeric scores. A tie does not pass, a judge that throws loses only
  its vote, and the async path asks every judge at once. Each judge's score, disagreement, ties and
  failures are in the metadata, and token usage is their total.
  ([#18](https://github.com/dvarahq/evals4j/issues/18))
- **`JudgeCalibration`**, how well a judge agrees with human labels: agreement and Cohen's kappa
  for pass/fail scores, Spearman and Pearson for numeric ones, and the cases where they disagree.
  Cases are matched by id, judge errors are counted apart from fails, and a statistic that cannot be
  computed is reported as undefined. ([#18](https://github.com/dvarahq/evals4j/issues/18))
- **`evals4j-opentelemetry`**, a new module whose `OpenTelemetryEvalTracer` records each score as
  an OpenTelemetry GenAI `gen_ai.evaluation.result` event on the scored call's trace, so any
  OpenTelemetry back end shows it beside the call. Depends only on `opentelemetry-api`. The
  convention is still in development upstream; the module follows it as of commit `10c8055`.
  ([#19](https://github.com/dvarahq/evals4j/issues/19))
- **`EvalRequest.traceContext()`**, a framework-free `TraceContext` naming the traced call an
  evaluation scores (trace id, span id, provider response id), so a score computed later or on
  another thread can still be recorded against that call.
- **`EvalTracer.onStart(runName, feedbackKey, request)`**, which receives the request being scored.
  It defaults to the two-argument `onStart`, so existing tracers are unaffected.
- **Human labels on dataset cases**: `DatasetCase.labels()`, keyed by feedback key, read from a
  `labels` object in JSON Lines or `label.<key>` columns in CSV.

### Fixed

- Few-shot examples on a prompt with attachments are appended as a text block after them, instead
  of throwing.
- Multi-turn simulations drop content blocks Chat Completions rejects, such as a Responses API
  model's `reasoning` blocks, from the trajectory.

## 0.5.0 — 2026-12-18

Evals4j's own work again: RAG scorers that check each claim and each retrieved passage, datasets and
experiments with run-to-run comparison, a background runner for scoring live traffic within a token
budget, and judge token usage throughout. It is still a port of OpenEvals 0.2.0. Upstream has since
released 0.2.1 to 0.2.5, which this release does not include; catching up is planned for 0.6.0
([#29](https://github.com/dvarahq/evals4j/issues/29)), and [PARITY.md](PARITY.md) records the gap.

### Added

- Judge token usage. `JudgeModel` gains `invokeStructuredWithUsage` and its async twin, returning a
  `JudgeResponse` with the parsed JSON and a `JudgeUsage` (input and output tokens). Their defaults
  report no usage, so a custom `JudgeModel` that only implements `invokeStructured` is unaffected.
  ([#23](https://github.com/dvarahq/evals4j/issues/23))
  - Both adapters read the provider's counts, on the native and prompted paths and the async path.
    A provider that reports none is recorded as unknown, not zero; Spring AI's zero-filled empty
    usage is read the same way.
  - `LlmAsJudge`, and the trajectory and code judges built on it, record their call's usage in the
    result's metadata under `judge_usage`; `JudgeUsage.of(result)` reads it back. `CodeLlmAsJudge`
    and the code checkers add an LLM extraction call's usage. When any call's usage is unknown the
    result records none, rather than a partial sum.
  - `FaithfulnessEvaluator`, `ContextRecallEvaluator` and `ContextPrecisionEvaluator` record
    their calls' usage too, and experiment results keep each score's usage, with
    `ExperimentResult.judgeUsage()` totalling the run.
  - `FakeJudgeModel.withUsage` scripts usage for offline tests.

  Not yet attributed: `JsonMatchEvaluator`'s judge calls, since one call can score several keys,
  and `SimulatedUser`, which is not an evaluator.

- `FaithfulnessEvaluator`, a claim-level faithfulness score for RAG answers. The judge splits the
  answer into standalone claims, then checks them all against the numbered context passages, and
  the score is the share the context supports. Each claim's verdict (`supported`, `contradicted` or
  `not_mentioned`) and the passage that decided it are in the metadata, and contradictions are
  counted on their own so a test can fail on any. Two judge calls per evaluation, whatever the
  answer's length; at most 30 claims are checked by default. An answer that asserts nothing scores
  1.0. Its prompts are evals4j's own and sit outside the upstream catalog and its checksums; see
  [PARITY.md](PARITY.md). ([#14](https://github.com/dvarahq/evals4j/issues/14))

  The metadata records the number of judge calls and their token usage.

- `ContextPrecisionEvaluator` and `ContextRecallEvaluator`, two retrieval scores to tune a
  retriever with. Precision has the judge mark each passage useful or not in one call and scores
  average precision over the useful ranks, so ranking a useful passage first counts for more; a
  reference answer is optional. Recall runs `FaithfulnessEvaluator`'s claim check on the reference
  answer and scores the share the passages cover; it fails without a reference answer. Both put a
  verdict per passage or claim in the metadata. ([#15](https://github.com/dvarahq/evals4j/issues/15))

- Datasets, experiments and run comparison, in a new `experiment` package in core.
  ([#16](https://github.com/dvarahq/evals4j/issues/16))
  - `Dataset` loads cases from JSON Lines or CSV, or is built in code. Each case has an id, inputs,
    and optional reference outputs and context; ids must be unique.
  - `Experiment` runs a task over the dataset in parallel, scores each answer with any evaluators,
    and returns an `ExperimentResult` in dataset order. A case whose task or scorer throws is
    recorded with its error and the run continues; failed cases are counted and left out of the
    means.
  - `ExperimentResult.writeJson` and `readJson` save and load a run. The file carries a schema
    version, and the reader refuses any other.
  - `ExperimentComparison` matches two runs by case id and lists the cases that improved or
    regressed, the average change per scorer over the cases compared, and the cases in only one run
    or failed in either.
  - `ExperimentAssert.assertNoRegression`, in `evals4j-junit5`, fails a build when a scorer's average
    drops further than a tolerance against a baseline result file.

  Each score's judge token usage is kept, when the scorer reports it.

- `BackgroundScorer`, for scoring a sample of live traffic without slowing it down.
  ([#17](https://github.com/dvarahq/evals4j/issues/17))
  - `submit` returns at once in every case and says what it did: queued, not sampled, budget spent,
    queue full, or stopped.
  - A sample rate, a cap on calls scored at once, and a bounded queue that drops rather than waits.
  - A token budget per period, charged from each result's judge usage. Sampling pauses once it is
    spent and resumes in the next period.
  - Results and errors go to callbacks on the worker threads. `metrics()` counts every outcome,
    tokens spent, and results that reported no usage, which the budget could not charge.

### Changed

- `EvalReport.readJson` now reads the `schema` field it has written since 0.4.0, and treats a
  baseline with any version other than 1 as no baseline, the same as a corrupt file: a newer shape
  read as this one could produce plausible but wrong means and trip or mask the `maxDrop` gate. A
  file with no `schema` field is read as version 1. Every file 0.4.0 wrote reads exactly as before.
  ([#4](https://github.com/dvarahq/evals4j/issues/4))

### Fixed

- The `evals4j.report.maxDrop` gate now fires on any Jupiter 5 or 6. In 0.4.0 it needed JUnit 5.13
  or newer with `junit.jupiter.extensions.store.close.autocloseable.enabled` left on, and otherwise
  went quiet with no warning. The run's state now implements Jupiter's older `CloseableResource` as
  well as `AutoCloseable`; Jupiter closes it through exactly one of the two, so the gate still runs
  once. Verified against JUnit 5.12.2, 5.14.0 and 6.0.3.
  ([#6](https://github.com/dvarahq/evals4j/issues/6))

### Dependencies

- `evals4j-core` now depends on `jackson-dataformat-csv`, for `Dataset.fromCsv`. It comes from the
  Jackson BOM already in use, at the same version as `jackson-databind`.

### Documentation

- Corrected the upstream re-check in [PARITY.md](PARITY.md). It read "upstream `main` is 65 commits
  past `43fd6af`", which conflated two comparisons: 65 is measured from the `openevals==0.2.0` tag
  (`cf22d62`), while `43fd6af` — the commit this port was reviewed at — is itself 63 commits past
  that tag, leaving `main` only 2 commits ahead of it. PARITY now names both bases and points the
  re-check at the reviewed commit, since that is the count that says anything about port work.

  The 0.4.0 entry below repeats the same mislabelling and is left standing as the historical record.

- Re-checked upstream again before release. It is no longer only dependency bumps: OpenEvals has
  released 0.2.1 to 0.2.5, with prompt wording, JSON-match, trajectory and simulation changes and a
  new graph module. PARITY.md now says so, and the port work is
  [#29](https://github.com/dvarahq/evals4j/issues/29).
- `RagEvaluatorsIT` checks the faithfulness, context-precision and context-recall prompts against a
  real model under `-Pit`, since they are evals4j's own and have no upstream tests behind them.

## 0.4.0 — 2026-08-04

Upstream OpenEvals is still unchanged since its 0.2.0 tag — 65 commits ahead of `43fd6af`, all of
them dependency and lockfile bumps — so this release is evals4j's own work again: it makes the report
show a trend, which its own docs had claimed since 0.2.0, and removes the per-evaluator tracer wiring
that 0.3.0's extension could not avoid.

### Added

- `EvalScope`, a tracer that evaluators fall back to when they were not given one. `ScorerRunner`
  consults it only for an evaluator with no tracer configured, so an explicit one — including
  `NO_OP` — always wins.

  It is a dynamic scope rather than a global default: opened by a caller, confined to that thread,
  closed again, and nesting restores what was there before. All four asynchronous hand-offs capture
  it and re-open it on the far side, since a thread-confined value does not follow work onto a pool.
- `EvalReport.writeJson` / `readJson` and a `writeMarkdown` overload taking a baseline, so a run can
  be compared against the one before it.
- `EvalReportExtension` writes that JSON beside the Markdown and reads it back as the next run's
  baseline, adding a change column to the table. `evals4j.report.maxDrop` optionally fails the run
  when a key falls further than that; it is evaluated once the run ends, because a key scored by two
  classes only has a complete mean once both have run.

  That end-of-run hook needs **JUnit 5.13 or newer**, which is when Jupiter began closing
  `AutoCloseable` values left in its store. On an older Jupiter, or with
  `junit.jupiter.extensions.store.close.autocloseable.enabled=false`, the report is still written but
  the gate never fires. Everything else in the extension works on any Jupiter 5.

### Changed

- **`@EvalSuite` no longer needs `.tracer(report)` on every evaluator.** It opens an `EvalScope`
  around each test carrying the run's report. Suites that pass a tracer explicitly are unaffected.
- Evaluators keep an unset tracer as `null` instead of collapsing it to `NO_OP` at construction,
  which is what lets the fallback happen. This includes
  `Evaluator.from(runName, feedbackKey, scorer)`, the entry point for custom evaluators, so a custom
  evaluator picks up an open scope exactly as a built-in one does. No effect on an evaluator that was
  given a tracer.

## 0.3.0 — 2026-08-04

The JUnit 5 extension 0.2.0 promised, and nothing else — `evals4j-junit5` is the only module that
changed. Upstream OpenEvals is still unchanged since its 0.2.0 tag.

### Added

- `EvalReportExtension`, the JUnit 5 extension 0.2.0 promised. Register it with `@ExtendWith`, take
  an `EvalReport` as a test parameter, and the report is created, shared across every class in the
  run and written out — no `@AfterAll` calling `writeMarkdown` by hand. The file defaults to
  `target/evals4j-report.md` and moves with the `evals4j.report` system property.

  Wiring a tracer into an evaluator stays explicit (`.tracer(report)`): an evaluator takes its tracer
  at construction, and a global default one would be shared mutable state across every module.
- `@EvalSuite`, a composed annotation equivalent to `@ExtendWith(EvalReportExtension.class)`. It
  carries no attributes on purpose — the obvious one would be a report path, but the report is one
  per run, so two classes naming different files would have no defensible winner.
- Automatic registration through `META-INF/services`, for a build that sets
  `junit.jupiter.extensions.autodetection.enabled=true` and wants no annotation at all. JUnit leaves
  autodetection off by default, so the jar on its own still changes nothing.

## 0.2.0 — 2026-08-03

Upstream OpenEvals has had no functional change since its 0.2.0 tag, so this release is about
evals4j itself: one real bug, two capabilities the docs promised but never shipped, and an
asynchronous path that did nothing.

### Fixed

- **Sandbox timeouts never fired.** Both `DockerSandboxRunner` and `LocalProcessSandboxRunner` read
  the child's stdout to EOF *before* calling `waitFor(timeout)`. Because that read only returns when
  the child closes the pipe, a hung process blocked forever and the timeout was never consulted.
  Draining stdout before stderr could also deadlock once the child filled the stderr pipe buffer.
  Both streams are now drained concurrently with the wait.
- **Timed-out containers were orphaned.** Destroying the `docker run` client does not stop the
  container it started; with `--rm` and no name there was no handle left to stop it, so it kept its
  memory and CPU reservation. Each run is now named and killed by name.
- **Multi-key results came back in a random order.** `ScorerOutput.Keyed` finished with
  `Map.copyOf`, whose iteration order is salted per JVM run, so the same code produced
  `json_match:<key>` results in a different order each time it ran — and `evaluate()`, which returns
  the first result, returned an arbitrary key's score. Insertion order is now preserved.

### Added

- `MicrometerEvalTracer`, auto-configured by the Spring Boot starter when the application has a
  `MeterRegistry`. Publishes `evals4j.evaluation.score` and `evals4j.evaluation.duration`, tagged by
  evaluator and feedback key. `EvalTracer`'s javadoc had claimed this shipped since 0.1.0.
- `SpringAiMessages.fromSpringAi` and `LangChain4jMessages.fromLangChain4j` for whole conversations,
  so a real agent run can be handed to the trajectory evaluators without hand-rolling the mapping.
  Tool calls keep their ids, names and arguments.
- `Evaluator.evaluateAsync(request, Executor)` and `evaluateAllAsync(request, Executor)`, for a pool
  sized for IO rather than the common pool.
- `MultiturnSimulation.runAsync`, which also scores its trajectory evaluators concurrently.
- `ScorerRunner.runAsync`, so tracer callbacks fire around asynchronous evaluations too.
- `TrajectoryLlmAsJudge` and `CodeLlmAsJudge` builders gained `system`, `outputSchema`,
  `fewShotExamples(List)` and `choices(List)`, plus `evaluateRaw` and the `feedbackKey()` /
  `runName()` accessors `LlmAsJudge` already had.
- `ExactMatch.withTracer` and `LevenshteinDistance.withTracer` — the two most-used evaluators were
  the two that could not be observed.
- `JavacEvaluator.replaceCompilerOptions`, since `compilerOptions` only ever appended to the
  warning-silencing defaults.
- `Automatic-Module-Name` on every published jar.

### Changed

- **Asynchronous evaluation is now genuinely asynchronous.** `evaluateAsync` used to wrap the
  blocking call in `supplyAsync` on the common pool, and `JudgeModel.invokeStructuredAsync` had no
  callers at all. The model-backed evaluators now compose over it, and `evaluateAsync` routes through
  `evaluateAllAsync` so an override takes effect for both. `JsonMatchEvaluator` judges rubric keys
  concurrently on this path rather than one after another.
- `EvaluatorResult.sourceRunId` is populated when a tracer returns a `CharSequence` from `onStart`.
  It was previously always null.
- `ExecutionEvaluator` now rejects a `fileName` set without a `command`, or the reverse. The defaults
  are `outputs.py` and `[python, outputs.py]`, so changing one alone silently ran the wrong file.
- The starter's optional `micrometer-observation` dependency is now `micrometer-core`, which is where
  `MeterRegistry` lives.
- CI builds on macOS as well as Linux, exercises `-Prelease` so javadoc breakage surfaces on the pull
  request rather than during a release, and runs the integration tests on a schedule.

### Documentation

- `evals4j-junit5` no longer describes itself as providing a JUnit "extension". It provides
  assertions and `EvalReport`, which you register and write out yourself; an extension is planned for
  0.3.0.
- PARITY.md notes that its "0.2.0" is upstream's version, not evals4j's.

## 0.1.0 — 2026

First release. A Java port of OpenEvals 0.2.0 (commit `43fd6af`) for Spring AI and LangChain4j: all
33 prompts byte-identical to upstream, the LLM-as-judge engine, the string, JSON-match and trajectory
evaluators, code evaluators with Docker and local sandboxes, multi-turn simulation, JUnit 5 support
and a Spring Boot starter.
