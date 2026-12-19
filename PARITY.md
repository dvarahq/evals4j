# Parity with OpenEvals

evals4j is a Java port of [OpenEvals](https://github.com/langchain-ai/openevals), reviewed at
commit `3bac6a5` (Python 0.2.5). This file records what maps to what, and every place the port behaves
differently.

## How parity is enforced

Behaviour is pinned to upstream's own test fixtures rather than to a reading of its source:

- `TrajectoryMatchParityTest` — 29 cases transcribed from
  `python/tests/trajectory/test_trajectory.py` and `test_trajectory_matcher_arg_order.py`, including
  the full mode × tool-args matrix.
- `JsonMatchParityTest` — 27 cases from `python/tests/test_json.py`, covering both levels of list
  aggregation and the empty-record and reordering fixes.
- `PromptParityTest` — SHA-256 of all 33 prompts, computed from the upstream Python sources at the
  commit above. Any edit to a prompt resource fails the build.

## API mapping

| OpenEvals | evals4j |
|---|---|
| `create_llm_as_judge` | `LlmAsJudge.builder()` |
| `exact_match` | `ExactMatch.create()` |
| `levenshtein_distance` | `LevenshteinDistance.create()` |
| `create_embedding_similarity_evaluator` | `EmbeddingSimilarity.create(EmbeddingProvider)` |
| `create_json_match_evaluator` | `JsonMatchEvaluator.builder()` |
| `create_trajectory_match_evaluator` | `TrajectoryMatchEvaluator.builder()` |
| `create_trajectory_llm_as_judge` | `TrajectoryLlmAsJudge.builder()` |
| `create_code_llm_as_judge` | `CodeLlmAsJudge.builder()` |
| `create_pyright_evaluator`, `create_mypy_evaluator` | `JavacEvaluator`, `CliCheckEvaluator` |
| `create_e2b_execution_evaluator` | `ExecutionEvaluator` + a `SandboxRunner` |
| `run_multiturn_simulation` | `MultiturnSimulation.builder().run()` |
| `create_llm_simulated_user` | `SimulatedUser.llm(...)` |
| `EvaluatorResult` | `EvaluatorResult` (`comment` still carries the judge's reasoning) |
| `openevals.prompts.*` | `Prompts.*` — same 33 names |

Feedback keys are unchanged: `exact_match`, `levenshtein_distance`, `embedding_similarity`,
`json_match:<key>` / `:average` / `:all`, `trajectory_{strict,unordered,subset,superset}_match`,
`code_correctness`. Run names follow upstream too, including `llm_as_judge` versus
`llm_as_<feedbackKey>_judge`.

## Intentional differences

### Upstream bugs fixed, not reproduced

**Uninitialized index in `superset` list mode.** *Fixed upstream in 0.2.1 (#216), so evals4j and
OpenEvals now agree; kept here as the record of why evals4j differed until then.* In `json/match.py`, the `superset` branch of
`_prepare_parameters` never initializes `best_match_idx` before its inner loop, unlike the
`same_elements`/`subset` branch which sets it to `None`. As a result the `if best_match_idx is not
None` guard reads a stale value from the previous iteration, its "there were extra reference items"
fallback is unreachable, and an empty `outputs` list raises `NameError`. evals4j initializes the
index per iteration, which makes the fallback reachable: a reference element with no output to pair
with is recorded and scores 0.

*Effect, up to OpenEvals 0.2.0:* differed from upstream only when the output list was shorter than
the reference list under `SUPERSET`, where upstream crashed or mispaired and evals4j scored the
unmatched reference 0.

**Missing zero-fill in the async JSON-match path.** Upstream's synchronous non-LLM branch fills
missing list indices with 0, and its async twin omits that block, so the same input scores
differently depending on which API you call. evals4j has one implementation and always fills.

### Structural differences

| upstream | evals4j | why |
|---|---|---|
| pyright / mypy evaluators | `JavacEvaluator` (JDK Compiler API, in-process) | The JVM analogue of "type-check the generated code", with nothing to install. `CliCheckEvaluator` keeps the shell-out shape for any other language. |
| E2B cloud sandbox | `SandboxRunner` SPI, Docker and local implementations | E2B has no Java SDK. Docker is the portable equivalent. |
| LangSmith run-tree metadata | `EvalTracer` SPI, with slf4j, Micrometer and OpenTelemetry implementations | No LangSmith Java SDK exists. **One of two upstream capabilities not reproduced**, with the experimental graph module — see below. |
| pytest / vitest plugin | `evals4j-junit5` | Assertions, `EvalReport`, and `@EvalSuite` — a JUnit `Extension` that supplies the report and writes it out, with `META-INF/services` registration for a module that wants no annotation. Under `@EvalSuite` the report attaches itself through an ambient `EvalScope`, reaching what the pytest plugin gets by patching itself in — without the patching. |
| separate `*_async` twin per evaluator | `evaluate` + `evaluateAsync` on one type | Java does not need duplicated call sites. |
| `code_extraction` via two bound tools | one structured-output schema with a `has_code` flag | Expresses the same choice through the single `JudgeModel` SPI, so it works with every adapter rather than only those exposing tool binding. |
| judge configured with a model-id string | a `JudgeModel` from an adapter | There is no `init_chat_model` in Java; the framework supplies the model. |
| scorer returns a tuple, dict, or bare value | `ScorerOutput.Single` / `ScorerOutput.Keyed` | Same four shapes, made explicit instead of inspected at runtime. |

### Additions beyond upstream

These have no OpenEvals counterpart. They add capability and change nothing a ported evaluator does,
but their behaviour is evals4j's own and no upstream fixture pins it.

**`FaithfulnessEvaluator`** (`rag` package, feedback key `faithfulness`). A claim-level score for RAG
answers, in the manner of Ragas and DeepEval: the judge splits the answer into claims, then checks
them all against the numbered context passages in a second call, and the score is the share
supported. Its two prompts, `FAITHFULNESS_CLAIMS_PROMPT` and `FAITHFULNESS_VERDICTS_PROMPT`, are
evals4j's own text. They live in `rag/` beside the evaluator rather than in `prompt/`, are not
exposed through `Prompts`, and are not in the checksum manifest: `Prompts` stays exactly the 33
upstream prompts, so `PromptParityTest` still means what it says.
`RAG_GROUNDEDNESS_PROMPT` is unchanged and remains the closest upstream equivalent.

**`ContextPrecisionEvaluator`** and **`ContextRecallEvaluator`** (`rag` package, feedback keys
`context_precision` and `context_recall`). Two retrieval scores where upstream's
`RAG_RETRIEVAL_RELEVANCE_PROMPT` gives one verdict for the passages as a whole. Precision has the
judge mark each passage useful or not in one call, and scores average precision over the useful
ranks. Recall runs faithfulness's claim check on the reference answer instead of the system's
output, reusing its two prompts. Precision's prompt, `CONTEXT_PRECISION_PROMPT`, is evals4j's own
and sits beside the others in `rag/`, outside `Prompts` and the checksums.

**Datasets and experiments** (`experiment` package; `ExperimentAssert` in `evals4j-junit5`). Load a
dataset from JSON Lines or CSV, run an application over it with any evaluators, save the result, and
compare two runs case by case. OpenEvals leaves this to LangSmith's `evaluate()` and its hosted
experiments, which have no Java SDK; this is a local, file-based equivalent and does not talk to
LangSmith. It uses only the existing `Evaluator` interface, so every ported evaluator runs in it
unchanged.

**Background scoring.** `BackgroundScorer` samples live calls and scores them off the request path,
with a bounded queue and a token budget. OpenEvals leaves online evaluation to LangSmith, which has
no Java SDK, so there is nothing upstream to match; the evaluators it runs are unchanged.

**`PanelEvaluator`** (`judge` package). Combines several judges of one criterion by majority vote,
or by mean for numeric scores, so one model's bias weighs less. Upstream has no panel; each judge
in it is an ordinary evaluator and scores exactly as it would alone.

**`JudgeCalibration`** (`experiment` package). Measures a judge's agreement with human labels
stored on dataset cases: agreement rate and Cohen's kappa for pass/fail scores, Spearman and
Pearson correlation for numeric ones. OpenEvals leaves this to LangSmith's annotation queues and
experiment views; this is a local equivalent that changes no evaluator.

### Prompt templating

Upstream prompts are Python `str.format` templates. `PromptTemplate` fills `{name}` placeholders
with one deliberate difference: a brace run that is not a well-formed `{identifier}` is left alone,
where Python raises. Interpolated values are frequently JSON, and a nested `{"a": 1}` should not
break formatting. A placeholder that *is* well-formed but has no supplied value still throws,
matching Python's `KeyError`.

### Not implemented

**LangSmith export.** OpenEvals stamps `__ls_framework`, `__ls_evaluator` and `__ls_language` onto
the LangSmith run tree and logs feedback through the pytest plugin. There is no LangSmith Java SDK,
and an untested hand-rolled REST client would be worse than none. The `EvalTracer` SPI is the seam
where such an implementation would go; `Slf4jEvalTracer`, `MicrometerEvalTracer` and `OpenTelemetryEvalTracer` ship today, and
the Spring Boot starter registers one automatically — Micrometer when the application has a
`MeterRegistry`, slf4j otherwise. A tracer that returns a run id from `onStart` has it recorded as
each result's `sourceRunId`, which is the hook an export implementation would use.

`OpenTelemetryEvalTracer` (`evals4j-opentelemetry`) covers much of the same need without LangSmith:
it records each score as a GenAI `gen_ai.evaluation.result` event on the scored call's trace, and
LangSmith, like most observability back ends, accepts OpenTelemetry. It is not a LangSmith export,
though: there is no run tree and no `__ls_*` metadata.

**The graph module.** Upstream's experimental, Python-only `openevals.graph` is not ported; see
[Not ported, and why](#not-ported-and-why) below.

**Streaming judges.** Neither upstream nor evals4j streams judge output; scores are read from a
complete structured response.

## Version

Ported from OpenEvals Python `0.2.5`, reviewed at commit `3bac6a5` (upstream `main` on 2026-12-18).
**Those version numbers are upstream's, not evals4j's**, which is easy to misread in release notes.

Up to evals4j 0.5.0 the port matched OpenEvals `0.2.0` at commit `43fd6af`. Upstream's `openevals==0.2.0`
tag is `cf22d62` (April 2026), and `43fd6af` was itself 63 commits past that tag, so counts measured
from the tag and from the reviewed commit differ; only the latter says anything about port work.

### Ported from 0.2.1 to 0.2.5

Caught up in [#29](https://github.com/dvarahq/evals4j/issues/29):

- **Prompts.** `PERCEIVED_ERROR_PROMPT`, `HALLUCINATION_PROMPT`, `TOXICITY_PROMPT` and
  `PII_LEAKAGE_PROMPT` now say what `true` means. Copied byte for byte and re-pinned in
  `prompt-checksums.txt`; the catalog is still 33 prompts.
- **Boolean score description.** The schema now tells the judge that `true` means yes for a yes/no
  question, and to follow the prompt when it says what `true` means.
- **Few-shot examples with attachments.** Appended as one more text block after the attachments.
  evals4j used to refuse this combination.
- **JSON match.** An empty `{}` record left without a partner now scores 0 in every list mode
  instead of vanishing, under upstream's `__openevals_empty_record` key. `SAME_ELEMENTS` looks for a
  full exact pairing before pairing greedily, so reordered records match. evals4j had both bugs.
- **Trajectory match.** A key-based override fails when a path is missing from either call, and
  custom tool-args matchers always get the model's arguments first, in subset and unordered modes
  too. evals4j had both bugs.
- **Simulation.** Content blocks Chat Completions rejects, such as a Responses API model's
  `reasoning`, are dropped from the trajectory.

Upstream's new fixtures for each fix are in the parity tests.

### Not ported, and why

- **`structured_output_kwargs`** on `create_llm_as_judge`. It passes options to LangChain's
  `with_structured_output`, chiefly `{"method": "json_schema"}` to force provider-native structured
  output. The adapters' `StructuredOutputMode.NATIVE` already does that, so there is nothing to add.
- **`system` on the trajectory LLM judge.** Added upstream in 0.2.1; `TrajectoryLlmAsJudge.Builder`
  has had `system(...)` since its first release.
- **The graph module** (`openevals.graph`). New, marked experimental, built on LangChain's decision
  models and LangSmith tracing, and shipped in Python only: upstream removed it from JavaScript
  "until Python settles". Left out until it stabilizes; porting it would be a feature decision, not
  catch-up.

### Re-checking

`PromptParityTest` checks the resources against the checksums pinned for the reviewed commit, so it
cannot notice upstream moving on. Re-check by hand before each release with
[the comparison against the reviewed commit](https://github.com/langchain-ai/openevals/compare/3bac6a5...main),
and read every change under `python/openevals/` other than dependency bumps.

Last re-checked on 2026-12-19, releasing evals4j 0.6.0: upstream `main` is still `3bac6a5`, with no
commits since, so there is no port work outstanding.
