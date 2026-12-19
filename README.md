# evals4j

[![build](https://github.com/dvarahq/evals4j/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/dvarahq/evals4j/actions/workflows/build.yml)
[![maven central](https://img.shields.io/maven-central/v/com.dvarahq.oss/evals4j-core?label=maven%20central)](https://central.sonatype.com/artifact/com.dvarahq.oss/evals4j-core)
[![license](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![java](https://img.shields.io/badge/java-17%2B-orange.svg)](#install)

Open-source evaluators for LLM applications on the JVM, for **Spring AI** and **LangChain4j**.

A Java port of LangChain's [OpenEvals](https://github.com/langchain-ai/openevals) — the same
LLM-as-judge engine, the same 33-prompt catalog, the same trajectory and structured-output matchers.
evals4j is an independent project and is not affiliated with or endorsed by LangChain, Inc.

Beyond the port, evals4j adds claim-level RAG scorers, datasets and experiments with run-to-run
comparison, a judge panel and calibration against human labels, background scoring of live traffic,
and scores on your OpenTelemetry traces.

Evals are to LLM applications what tests are to ordinary software: a way to find out whether a
prompt change made things better or worse before your users do.

```java
LlmAsJudge conciseness = LlmAsJudge.builder()
        .prompt(Prompts.CONCISENESS_PROMPT)
        .feedbackKey("conciseness")
        .model(judge)
        .build();

EvaluatorResult result = conciseness.evaluate(
        "How is the weather in San Francisco?",
        "Thanks for asking! The current weather in San Francisco is sunny and 90 degrees.");

result.score();    // false
result.comment();  // "The response includes an unnecessary pleasantry ... Thus, the score should be: false."
```

---

## Install

Requires **Java 17+**. Add the BOM, then whichever modules you need.

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>com.dvarahq.oss</groupId>
      <artifactId>evals4j-bom</artifactId>
      <version>0.6.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
```

| module | what it gives you |
|---|---|
| `evals4j-core` | every evaluator, the prompt catalog, the SPI. No AI-framework dependency. |
| `evals4j-springai` | drives evaluators with a Spring AI `ChatModel` |
| `evals4j-langchain4j` | drives evaluators with a LangChain4j `ChatModel` |
| `evals4j-spring-boot-starter` | auto-configures whichever of the two is on your classpath |
| `evals4j-sandbox` | Docker and local sandbox runners, for evaluating generated code |
| `evals4j-junit5` | assertions, and `@EvalSuite` to report the trend across runs |
| `evals4j-opentelemetry` | records each score on the scored call's OpenTelemetry trace |

Runnable examples live in [`evals4j-examples`](evals4j-examples) — start with
[`AgentTrajectoryExample`](evals4j-examples/src/main/java/com/dvarahq/oss/evals4j/examples/AgentTrajectoryExample.java),
which needs no API key.

### Spring Boot

Add the starter and you are done — an existing `ChatModel` bean is enough.

```xml
<dependency>
  <groupId>com.dvarahq.oss</groupId>
  <artifactId>evals4j-spring-boot-starter</artifactId>
</dependency>
<dependency>
  <groupId>com.dvarahq.oss</groupId>
  <artifactId>evals4j-springai</artifactId>
</dependency>
```

```java
@Autowired JudgeModel judge;   // auto-configured from your ChatModel
```

### Without Spring Boot

```java
// Spring AI
JudgeModel judge = SpringAiJudgeModel.of(chatModel);

// LangChain4j
JudgeModel judge = LangChain4jJudgeModel.of(chatModel);
```

### Scoring a real agent run

To judge the path an agent actually took, convert its conversation and hand it to a trajectory
evaluator. Tool calls keep their ids, names and arguments, which is what the matchers compare on.

```java
List<ChatMessage> trajectory = SpringAiMessages.fromSpringAi(messages);
// or LangChain4jMessages.fromLangChain4j(chatMemory.messages());

evaluator.evaluate(EvalRequest.of(null, trajectory, referenceTrajectory));
```

---

## LLM-as-judge

The centrepiece. A model grades an output against a prompt, and returns a structured score plus its
reasoning.

```java
LlmAsJudge judge = LlmAsJudge.builder()
        .prompt(Prompts.CORRECTNESS_PROMPT)
        .feedbackKey("correctness")
        .model(judgeModel)
        .build();

EvaluatorResult result = judge.evaluate(
        "Who was the first president of the United States?",
        "John Adams",
        "George Washington");   // reference
```

**Score shapes.** Boolean by default; `.continuous(true)` for 0.0–1.0; `.choices(0.0, 0.5, 1.0)` to
restrict it to specific values. Choices win over continuous.

**Reasoning** is on by default. It costs tokens, but it is what makes a low score actionable — and
the schema forces the model to reason before it scores, which measurably improves consistency. Turn
it off with `.useReasoning(false)`.

**Extra prompt variables** are supplied per call:

```java
judge.evaluate(EvalRequest.builder()
        .outputs(answer)
        .variable("context", retrievedDocuments)   // fills {context}
        .build());
```

**Few-shot examples** calibrate the judge:

```java
.fewShotExample(FewShotExample.of("2+2?", "4", true, "correct and direct"))
.fewShotExample(FewShotExample.of("2+2?", "Well, mathematically...", false, "padded"))
```

**Custom output schema** for classification rather than scoring — read it with `evaluateRaw`:

```java
JsonNode raw = LlmAsJudge.builder()
        .prompt("Classify: {outputs}")
        .model(judgeModel)
        .outputSchema(mySchema)
        .build()
        .evaluateRaw(EvalRequest.ofOutputs(ticket));
```

**A panel of judges** combines several judges of the same criterion, to reduce one model's bias:

```java
PanelEvaluator panel = PanelEvaluator.builder()
        .feedbackKey("correctness")
        .judge("gpt", gptJudge)
        .judge("claude", claudeJudge)
        .judge("gemini", geminiJudge)
        .build();
```

- **Pass/fail scores** are decided by majority vote. A tie does not pass: it scores `false` with
  `panel_tie: true`. A panel with an even number of judges logs a warning, since it can tie.
- **Numeric scores** are averaged.
- **Each judge's score** is in the metadata under `panel_scores`, and `panel_disagreement` says
  whether they differed.
- **A judge that throws** doesn't vote and is listed under `panel_failed`. If fewer than half the
  judges answer, the panel throws.
- **Async:** `evaluateAsync` asks every judge at once.
- **Token usage** is the judges' total, recorded only when every judge answered and reported it.

---

## Prompt catalog

33 prompts, copied verbatim from OpenEvals and verified byte-for-byte by a checksum test.

| category | prompts |
|---|---|
| **quality** | `CORRECTNESS`, `CONCISENESS`, `HALLUCINATION`, `ANSWER_RELEVANCE`, `CODE_CORRECTNESS` (+ `_WITH_REFERENCE_OUTPUTS`), `PLAN_ADHERENCE`, `LAZINESS` |
| **rag** | `RAG_GROUNDEDNESS`, `RAG_HELPFULNESS`, `RAG_RETRIEVAL_RELEVANCE` |
| **safety** | `TOXICITY`, `FAIRNESS` |
| **security** | `PII_LEAKAGE`, `PROMPT_INJECTION`, `CODE_INJECTION` |
| **trajectory** | `TRAJECTORY_ACCURACY` (+ `_WITH_REFERENCE`), `TOOL_SELECTION` |
| **conversation** | `PERCEIVED_ERROR`, `WINS`, `TASK_COMPLETION`, `KNOWLEDGE_RETENTION`, `USER_SATISFACTION`, `AGENT_TONE`, `LANGUAGE_DETECTION`, `SUPPORT_INTENT` |
| **image** | `EXPLICIT_CONTENT`, `SENSITIVE_IMAGERY` |
| **voice** | `AUDIO_QUALITY`, `TRANSCRIPTION_ACCURACY`, `USER_INTERRUPTS`, `VOCAL_AFFECT` |

Each constant's Javadoc lists the variables it needs. Notably: the RAG prompts want `{context}`,
`PLAN_ADHERENCE` wants `{plan}`, the injection prompts grade `{inputs}` only, and the conversation
and trajectory prompts take a whole message list as `outputs`.

### Which RAG evaluator?

| evaluator | compares | needs a reference? |
|---|---|---|
| correctness | answer vs. expected answer | yes |
| helpfulness | answer vs. question | no |
| groundedness | answer vs. retrieved context | no |
| faithfulness | each claim in the answer vs. retrieved context | no |
| retrieval relevance | retrieved context vs. question | no |
| context precision | each passage vs. question, weighted by rank | optional |
| context recall | retrieved context vs. each claim in the expected answer | yes |

Groundedness gives one verdict for the whole answer. `FaithfulnessEvaluator` splits the answer into
claims and checks each one, so one wrong sentence in a long answer costs a fraction of the score
rather than all of it, and the result says which claim failed:

```java
FaithfulnessEvaluator faithfulness = FaithfulnessEvaluator.builder().model(judgeModel).build();

EvaluatorResult result = faithfulness.evaluate(EvalRequest.builder()
        .inputs(question)
        .outputs(answer)
        .variable("context", retrievedPassages)   // List<String>, or one String
        .build());

result.score();                            // share of claims the context supports, 0.0–1.0
result.metadata().get("contradicted");     // contradictions, counted on their own
result.metadata().get("claims");           // each claim, its verdict and the deciding passage
```

It makes two judge calls whatever the answer's length, and checks at most 30 claims
(`.maxClaims(n)` to change). An answer that asserts nothing, such as "I don't know", scores 1.0.

To tune the retriever rather than the generator, score the passages themselves.
`ContextPrecisionEvaluator` asks whether the useful passages were ranked first: one judge call marks
each passage useful or not, and the score is average precision, so a useful passage at rank 1 counts
for more than one at rank 10. `ContextRecallEvaluator` asks whether the passages hold everything the
expected answer needs: it runs the faithfulness check on `referenceOutputs` instead of the system's
output, and fails without one. Pass the passages in rank order.

```java
EvalRequest request = EvalRequest.builder()
        .inputs(question)
        .referenceOutputs(expectedAnswer)          // required for recall, optional for precision
        .variable("context", retrievedPassages)    // best first
        .build();

ContextPrecisionEvaluator.builder().model(judgeModel).build().evaluate(request);
ContextRecallEvaluator.builder().model(judgeModel).build().evaluate(request);
```

These three are evals4j's own additions, with their own prompts, and not part of the upstream
catalog.

### Multimodal

Prompts with an `{attachments}` placeholder take images or audio, spliced in as content blocks:

```java
judge.evaluate(EvalRequest.builder()
        .inputs("describe this")
        .outputs(caption)
        .attachment(Attachment.ofUrl("https://example.com/photo.png"))
        .build());
```

---

## Evaluators that need no model

```java
ExactMatch.create()               // canonical JSON, map key order ignored
LevenshteinDistance.create()      // normalized similarity in [0,1]
EmbeddingSimilarity.create(embeddings)   // cosine (default) or dot product
```

### Structured output

Compare extracted objects key by key. Keys with a rubric are judged by a model; the rest are
compared for equality — which is exactly what you want when one field is a free-text summary and the
rest are exact values.

```java
Evaluator evaluator = JsonMatchEvaluator.builder()
        .excludeKeys("id", "extracted_at")
        .rubric("summary", "Does the summary capture the main points of the reference?")
        .model(judgeModel)
        .build();

List<EvaluatorResult> results = evaluator.evaluateAll(
        EvalRequest.of(null, extracted, expected));
// json_match:summary, json_match:customer_name, ...
```

Add `.aggregator(AVERAGE)` or `.aggregator(ALL)` to collapse to one score. Lists are supported with
four pairing strategies (`.listMatchMode(...)`) and a second aggregation across elements
(`.listAggregator(...)`).

### Agent trajectories

Compare the tool calls an agent made against a reference run.

```java
Evaluator evaluator = TrajectoryMatchEvaluator.builder()
        .matchMode(TrajectoryMatchMode.SUPERSET)          // agent did at least the reference calls
        .toolArgsMatchMode(ToolArgsMatchMode.EXACT)
        .overrideOnKeys("book_flight", "flight_no")       // ignore the timestamp on this one tool
        .build();
```

| mode | passes when |
|---|---|
| `STRICT` | same messages, same roles, same tool calls (message *content* is never compared) |
| `UNORDERED` | same set of tool calls, any order or grouping |
| `SUBSET` | every call the agent made appears in the reference — it may do less |
| `SUPERSET` | every reference call was made — it may do more |

Per-tool overrides take a match mode, a list of dotted argument paths (`"time.start"`), or your own
predicate.

When there is no single correct path, judge it instead:

```java
TrajectoryLlmAsJudge.builder().model(judgeModel).build()
        .evaluate(EvalRequest.ofOutputs(messages));
```

---

## Generated code

```java
// Does it compile? Uses the JDK Compiler API in-process — nothing to install.
JavacEvaluator.builder()
        .extractionStrategy(CodeExtractionStrategy.MARKDOWN_CODE_BLOCKS)
        .build();

// Does it run? Needs a sandbox.
ExecutionEvaluator.builder()
        .sandbox(DockerSandboxRunner.builder().image("python:3.12-slim").build())
        .fileName("outputs.py")
        .command("python", "outputs.py")
        .build();

// Does it do what was asked?
CodeLlmAsJudge.builder().model(judgeModel).build();

// Any other checker: mypy, tsc, ruff, shellcheck.
CliCheckEvaluator.builder().command("mypy", "--ignore-missing-imports").fileName("outputs.py").build();
```

Extraction strategies: `NONE`, `MARKDOWN_CODE_BLOCKS` (skips shell and JSON blocks), `LLM`, or your
own function. When nothing can be extracted the result is a failure carrying
`code_extraction_failed` metadata, not an exception.

> **Running model-generated code is running untrusted input.** `DockerSandboxRunner` defaults to no
> network, capped memory and CPU, a read-only root filesystem, and all Linux capabilities dropped.
> `LocalProcessSandboxRunner` is *not* a security boundary — it is for CI and for code you wrote.

---

## Multi-turn simulation

Some failures only appear over several turns. Simulate a user, let your app respond, and score the
whole transcript.

```java
SimulationResult result = MultiturnSimulation.builder()
        .app((message, threadId) -> myAgent.chat(threadId, message.text()))
        .user(SimulatedUser.llm("You are a customer whose order never arrived.", judgeModel))
        .maxTurns(5)
        .stopWhen((trajectory, turn) -> mentionsRefund(trajectory))
        .trajectoryEvaluator(LlmAsJudge.builder()
                .prompt(Prompts.TASK_COMPLETION_PROMPT)
                .feedbackKey("task_completion")
                .model(judgeModel)
                .build())
        .run();

result.trajectory();        // the full conversation
result.evaluatorResults();  // the scores
```

The app receives only the newest user message and a stable `threadId`, so the simulation exercises
your app's own memory rather than replaying a transcript into it. `SimulatedUser.scripted(...)`
takes a fixed list instead.

---

## In your test suite

```java
@Test
void answersStayConcise() {
    EvalAssert.assertPassed(conciseness.evaluate(question, myApp.answer(question)));
}

@Test
void answersStayCorrect() {
    EvalAssert.assertScoreAtLeast(0.8, correctness.evaluate(question, answer, reference));
}
```

Failure messages carry the judge's reasoning, because "expected true but was false" tells you
nothing about an LLM score.

`EvalReport` implements `EvalTracer`; register it on your evaluators and write a summary at the end
of the run — the trend across runs is what matters, not one pass or fail.

`@EvalSuite` does the bookkeeping: it supplies the report as a test parameter, shares one across
every class in the run, and writes it out, so no suite needs an `@AfterAll` calling `writeMarkdown`.

```java
@EvalSuite
class ConcisenessEvalTest {

    @Test
    void staysConcise() {
        LlmAsJudge judge = LlmAsJudge.builder()
                .prompt(Prompts.CONCISENESS_PROMPT)
                .model(judgeModel)
                .build();

        EvalAssert.assertPassed(judge.evaluate(question, answer));
    }
}
```

No `.tracer(...)` anywhere: the extension opens an `EvalScope` around each test, and an evaluator
built without a tracer reports into whatever scope is open. An evaluator that *was* given one keeps
it — configured always beats ambient — so a suite mixing the two behaves as written. Take an
`EvalReport` parameter when you want to assert on the collected results directly.

The report goes to `target/evals4j-report.md`, or wherever `-Devals4j.report=…` says. One file
covers the whole run rather than one per class, because a mean drifting from 0.9 to 0.7 over a month
is the signal, and per-class files fragment it.

A `.json` twin is written beside it and read back next run as a baseline, which is what puts the
change column in the table:

| evaluator | mean score | n | change |
|---|---|---|---|
| conciseness | 0.870 | 30 | -0.030 |

Keep that file between runs — commit it, or cache it in CI — and the report shows movement rather
than a snapshot. `-Devals4j.report.maxDrop=0.05` fails the run when a key falls further than you will
tolerate.

If a whole module is eval suites and even the annotation is noise, set
`junit.jupiter.extensions.autodetection.enabled=true` and drop it; the extension registers itself
through `META-INF/services`. JUnit leaves autodetection off by default, so nothing happens until you
ask for it.

---

## Running evaluations concurrently

`evaluateAsync` composes over the model's own asynchronous call rather than parking a blocking one on
a thread, and `MultiturnSimulation.runAsync` scores its trajectory evaluators together. Judge calls
are network calls, so give them a pool sized for waiting rather than the common pool:

```java
ExecutorService pool = Executors.newFixedThreadPool(16);
List<CompletableFuture<EvaluatorResult>> scores = cases.stream()
        .map(c -> judge.evaluateAsync(EvalRequest.of(c.question(), c.answer()), pool))
        .toList();
```

The JSON-match evaluator judges each rubric key concurrently on this path, instead of one after
another.

---

## In production

An application with a Micrometer `MeterRegistry` gets a `MicrometerEvalTracer`
automatically from the starter, publishing `evals4j.evaluation.score` and
`evals4j.evaluation.duration` tagged by evaluator and feedback key. Boolean scores record as 0 or 1,
so the mean is the pass rate.

### Scores on your OpenTelemetry traces

If you already trace LLM calls with OpenTelemetry, `evals4j-opentelemetry` records each score on
the trace of the call it scored, so Langfuse, Phoenix, Grafana or any other OpenTelemetry back end
shows it beside the call:

```java
EvalTracer tracer = OpenTelemetryEvalTracer.create(openTelemetry);   // or create() for the global one
LlmAsJudge judge = LlmAsJudge.builder()
        .prompt(Prompts.CORRECTNESS_PROMPT)
        .model(judgeModel)
        .tracer(tracer)
        .build();
```

- **Each score is a `gen_ai.evaluation.result` event,** in the shape the OpenTelemetry GenAI
  semantic conventions define. It carries `gen_ai.evaluation.name`, `gen_ai.evaluation.score.value`,
  `gen_ai.evaluation.score.label` (`pass` or `fail`, for pass/fail scores), and
  `gen_ai.evaluation.explanation`. A scorer that throws gives `error.type`. Judge token usage is under
  `evals4j.judge.*`.
- **Scoring inside the call's span** just works: the event is parented to the current span.
- **Scoring later or on another thread,** as `BackgroundScorer` and experiments do, needs the call's
  identity on the request. Capture it inside the call:

  ```java
  scorer.submit(EvalRequest.builder()
          .inputs(question).outputs(answer)
          .traceContext(OpenTelemetryEvalTracer.currentTraceContext())
          .build());
  ```

- **With no span,** the event is emitted without a parent and `evals4j.evaluation.linked` is
  `false`. If you set the provider's response id with `TraceContext.ofResponseId("chatcmpl-123")`,
  it carries `gen_ai.response.id`, so a back end can still correlate it.
- **The convention is still in development** upstream, so its attribute names may change. The
  module follows the event as defined at `semantic-conventions-genai` commit `10c8055`. It depends
  only on `opentelemetry-api`; your application brings the SDK and exporters.

### Scoring live traffic in the background

`BackgroundScorer` scores a sample of production calls without slowing them down or overspending:

```java
BackgroundScorer scorer = BackgroundScorer.builder()
        .evaluator(conciseness)
        .sampleRate(0.05)              // score 5% of calls
        .concurrency(4)                // judge calls in flight at once
        .queueCapacity(1_000)          // sampled calls waiting for a worker
        .tokenBudgetPerHour(200_000)   // pause sampling once spent
        .onResult(call -> store(call.results()))
        .build();

scorer.submit(EvalRequest.of(question, answer));   // returns at once, always
```

- **`submit` never blocks.** It returns a `Submission` saying what happened: `QUEUED`,
  `NOT_SAMPLED`, `BUDGET_SPENT`, `QUEUE_FULL` or `STOPPED`. A full queue drops the call rather
  than waiting.
- **The budget counts what results report.** Each result's `judge_usage` is charged to the current
  period, and sampling pauses until the next one once it's spent. Calls already queued still run,
  so a period can end slightly over. An evaluator that reports no usage can't be charged;
  `metrics().resultsWithoutUsage()` counts those results so the gap is visible.
- **`metrics()`** gives calls submitted, sampled, queued, scored, failed and dropped, tokens spent,
  and whether the budget is currently spent.
- **Close it on shutdown.** `close()` stops taking calls and gives queued ones the shutdown timeout
  (30 seconds by default) to finish. Worker threads are daemons, so a forgotten runner never keeps
  the JVM up.

Storing or charting the results is left to the callback.

---

## Experiments

`@EvalSuite` tracks a trend across test runs. To change a prompt, a model or a retriever and see
*which cases* got better or worse, run both versions over the same dataset and compare them.

```java
Dataset dataset = Dataset.fromJsonLines(Path.of("evals/support.jsonl"));   // or fromCsv, or Dataset.of(...)

ExperimentResult result = Experiment.builder()
        .name("prompt-v2")
        .dataset(dataset)
        .task(c -> assistant.answer((String) c.inputs()))
        .evaluators(correctness, faithfulness)
        .concurrency(8)
        .build()
        .run();

result.writeJson(Path.of("target/experiments/prompt-v2.json"));

ExperimentComparison diff = ExperimentComparison.of(
        ExperimentResult.readJson(Path.of("evals/baseline.json")), result);
System.out.println(diff.toMarkdown());   // average change per scorer, then the cases that moved
```

A dataset row has an `id`, `inputs`, and optionally `reference_outputs` and `context` (one passage,
or a list of them for the RAG scorers); any other field is kept as metadata. JSON Lines keeps each
value's JSON shape. In CSV every value is a string, and a `context` cell holding a JSON array of
strings is read as several passages.

- **Cases run in parallel** up to `concurrency`, and results come back in dataset order.
- **A case that throws** — the application or a scorer — is recorded with its error and no score,
  and the run carries on. Failed cases are counted on their own and left out of the means.
- **Comparisons match cases by id.** A case in only one run, or failed in either, is listed rather
  than compared, so the averages are over the same cases on both sides.
- **The result file is versioned**, and `readJson` refuses a version it does not know.
- Each row records the output, every score and comment, each score's judge token usage when the
  scorer reports it, and the time taken. `result.judgeUsage()` totals the run.

To fail the build on a regression, keep a baseline result file with the code and assert against it:

```java
ExperimentAssert.assertNoRegression(Path.of("evals/baseline.json"), result, 0.05);
```

The assertion fails when any scorer's average falls by more than the tolerance, and its message
lists the cases that fell. A missing baseline file fails too, so a mistyped path cannot switch the
check off.

### Can the judge be trusted?

A judge's score is only useful if it agrees with people. Give some cases human labels, keyed by the
judge's feedback key, along with the answer the label describes:

```json
{"id": "q1", "inputs": "Capital of France?", "outputs": "Lyon", "labels": {"correctness": false}}
```

In CSV, use one column per key: `label.correctness`. Then calibrate the judge:

```java
JudgeCalibration report = JudgeCalibration.run(dataset, judge, "correctness");
report.kappa();              // agreement beyond chance
report.disagreements();      // the cases to read, widest gap first
System.out.println(report.toMarkdown());
```

- **Pass/fail scores** get the agreement rate and Cohen's kappa, plus a pass/fail breakdown. A pass
  rate alone misleads: two judges that both pass 95% can agree with humans completely, or on none of
  the failures.
- **Numeric scores** get Spearman rank correlation, with Pearson alongside.
- **Cases are matched by id**, so the results' order doesn't matter.
- **A judge error is not a fail.** A case whose run failed is listed under `errors()` and left out
  of every statistic.
- **An undefined statistic is reported as "undefined"**, not as 0 or 1: kappa when the judge and the
  humans give the same single verdict throughout, and a correlation when either side has no
  variance.

To calibrate scores you already have, use `JudgeCalibration.of(dataset, result, "correctness")`.

---

## Writing your own

```java
Evaluator startsWithGreeting = Evaluator.from(
        "greeting_check", "greeting",
        request -> ScorerOutput.of(
                request.outputs().toString().startsWith("Hello"),
                "checked the opening words"));
```

`ScorerRunner` turns the output into results and fires the tracer, so a custom evaluator behaves
like a built-in one.

---

## Structured output and providers

The judge asks the model for JSON conforming to a schema. Providers differ in how well they support
that, so both adapters take a `StructuredOutputMode`:

- **`AUTO`** (default) — use the provider's schema enforcement, fall back to prompting if it is
  rejected. Spring AI goes through `StructuredOutputChatOptions`; LangChain4j through
  `JsonRawSchema`, which passes the schema through untouched.
- **`NATIVE`** — require provider-side enforcement, fail if unsupported.
- **`PROMPTED`** — put the schema in the prompt and recover the JSON from the reply. Works with any
  model, including local ones.

Prompted-mode recovery scans for a brace-balanced region, ignoring braces inside string literals, so
a fenced or chatty reply still parses.

### Token usage

Both adapters read the provider's token counts, and the judge evaluators record them on the result:

```java
JudgeUsage usage = JudgeUsage.of(result);   // null when unknown
usage.inputTokens();
usage.outputTokens();
```

`LlmAsJudge` records its call, and so do the trajectory and code judges built on it. `CodeLlmAsJudge`
and the code checkers also count an LLM code-extraction call. The faithfulness and context-recall
evaluators record both their calls, and context precision its one. Usage is never guessed: a provider that
reports none, or an evaluation where any one call's usage is unknown, records nothing rather than a
partial or zero count. `JsonMatchEvaluator`'s judge calls are not attributed to its per-key results,
since one call can score several keys.

A custom `JudgeModel` that implements only `invokeStructured` keeps working and reports no usage. To
report it, override `invokeStructuredWithUsage` (and its async twin) and return a `JudgeResponse`.

---

## Build

```bash
./mvnw verify                # unit tests, fully offline, no API key
OPENAI_API_KEY=... ./mvnw -Pit verify   # plus end-to-end tests against a real model
```

Sandbox tests requiring Docker skip themselves when no daemon is reachable. The examples are
compiled on every build, so an API change that breaks them breaks CI.

Publishing to Maven Central is handled by the [`release` workflow](.github/workflows/release.yml) —
it needs the Central and GPG secrets set on the repository.

---

## Differences from OpenEvals

Documented in [PARITY.md](PARITY.md), including where a bug in upstream was fixed rather than
reproduced.

evals4j 0.6.0 ports OpenEvals Python 0.2.5. Releases up to 0.5.0 ported 0.2.0; 0.6.0 brought in
0.2.1 to 0.2.5, which change four prompts and fix some JSON-match and trajectory edge cases.

## License

MIT. Prompt texts and several algorithms are derived from OpenEvals (MIT, © 2025 LangChain, Inc.) —
see [NOTICE](NOTICE).
