# 14. The way of a question is told as a path, by OpenTelemetry's SDK

2026-12-29, accepted. The fetcher first; the collector later.

**Situation.** Why a job was late, or why some hundred were given up, takes queries by hand: the metrics count and the log has single lines. A trace of OpenTelemetry says for one question where its time went and why it failed. A job's `trace` is CERN's text about it, so a trace of OpenTelemetry is called a **path** here.

## Decision

**The SDK by hand, not the Java agent.** Spans of our own by [the API](https://opentelemetry.io/docs/languages/java/api/), recorded by [the SDK](https://opentelemetry.io/docs/languages/java/sdk/) with its [autoconfiguration](https://opentelemetry.io/docs/languages/java/configuration/) and its OTLP exporter over HTTP with the Java machine's own client (`opentelemetry-exporter-sender-jdk` in place of the default sender, which brings OkHttp and Kotlin). 14 jars, 1.5 MB, in `/app/otel` of the image, each pinned with its checksum ([`ADD --checksum`](https://docs.docker.com/reference/dockerfile/#add---checksum)). Attribute names by the semantic conventions for [errors](https://opentelemetry.io/docs/specs/semconv/general/recording-errors/), [remote calls](https://opentelemetry.io/docs/specs/semconv/rpc/rpc-spans/) and [databases](https://opentelemetry.io/docs/specs/semconv/db/database-spans/), the others under `alice.`.

**Settings only by the usual `OTEL_...` variables.** Off unless `OTEL_EXPORTER_OTLP_ENDPOINT` or `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` is set: then no class of OpenTelemetry is loaded and no thread of it started. The program's own defaults, which the variables replace: protocol `http/protobuf`, no metrics and no logs by this way (the SDK would send both), 5 s for an export, 8,192 spans waiting, 512 links (the SDK's 128 would drop most of a write's without a word).

**A path is one question and what comes of it**, so that it is complete within seconds: whoever decides behind us which paths are kept ([tail sampling](https://github.com/open-telemetry/opentelemetry-collector-contrib/tree/main/processor/tailsamplingprocessor)) waits for that.

| Span | What |
|---|---|
| `question jdl`, `status`, `trace` | the root: which jobs, the how manieth time, how long they waited; ends when its answer is written |
| `connect` | a new connection, where one is needed |
| `wait for the brake` | for the turn and for the limit |
| `GetJDL`, `GetPS`, `GetTraceLog` | from the last byte sent to the answer read: bytes, error |
| `read the answer` | the row, and the course of a trace |
| `wait for a text thread`, `mask and pack the text` | the text of a trace, as one span |
| `wait for the writer`, `write` | until the writer takes the answer, and until its rows are written |

A write takes up to 500 answers: a span of its own, `write answers`, with [links](https://opentelemetry.io/docs/specs/otel/overview/#links-between-spans) to those of the questions that are recorded, and one `database write` for each statement. A look at the database is a span with the number of jobs found.

**A span says only what `Spans.Key` lists**: numbers of jobs, kinds, counts, bytes, seconds, sorts, the computing element. No text of a trace, no description, user, path or file name, and no message of an exception: the sort is `Log.sort`, classes and places in the code. A test holds the list. `job.site` is not there: the site of a job is named in the database (`site_names`), the program knows the computing element that the trace names.

**Status ERROR** with `error.type` for a question that failed, and for what is no error of its own and is to be found: `given_up`, `late` (a first question after 1,200 s, what `JobDetailsLate` alerts on), `lease_ended`, `refused` by the database, `course_refused`, `text_withheld`, `text_not_kept`. A statement that succeeds at a later try is no error: `alice.write.attempts` says that it took more than one.

**Log lines about a job** end with `trace_id=` and `span_id=` ([the fields](https://opentelemetry.io/docs/specs/otel/compatibility/logging_trace_context/)), where the path is recorded.

## Never at the cost of the collection

- Everything that knows OpenTelemetry is one class, `OtelSpans`, behind `Spans`, which does nothing where paths are off. Whatever fails in there, a missing class or a full memory included, turns paths off for good and says so in one line; nothing else notices. A memory that stays full still ends the fetcher, by what it takes for itself.
- Spans wait in a queue that drops when it is full; a thread of the SDK sends them. A receiver that is away, slow or refusing costs spans only.
- One export at a time. The Java client's time limit ends with the head of an answer, so one that stalls after it never ends, and each further export held a connection more. While one is under way the next is dropped; after a minute it is given up, so that a receiver that starts again gets the paths, and no more than 8 are ever left hanging. (An answer is cut off at 4 MiB by the exporter itself.)
- The threads of the SDK and of the HTTP client are in a thread group of their own: the death of one does not end the fetcher, as that of its own threads does, but ends the paths, as nobody would send them.
- What the SDK itself would log quotes exceptions: its loggers are off, and the program says, once per change, that the receiver does not take the paths.
- At the end the queue is sent for 0.25 s at most. The Java machine then ends some 0.3 s later than without paths, as it [waits for threads in native code](https://github.com/openjdk/jdk11u/blob/master/src/hotspot/share/runtime/vmOperations.cpp), the HTTP client's selector here: 0.5 s in all with a receiver that does not answer (0.61 s against 0.11 s on a CI runner). **In the pod none of this happens:** the chart starts Java from a shell that waits for it, so Java gets no SIGTERM and is killed after `terminationGracePeriodSeconds`, as before (tried on 29 December 2026 in a PID namespace, with dash and the image's Java; with `exec` in front of Java the signal does arrive). The spans of the last seconds are lost there.

## Which are kept

Until the stack decides behind us, a share is chosen at the start: `OTEL_TRACES_SAMPLER=parentbased_traceidratio` with `OTEL_TRACES_SAMPLER_ARG=0.02`, the chart's default where an endpoint is set. A failed question is then recorded as seldom as another one. With the decision behind, the sampler goes to `parentbased_always_on`.

## Considered

| | |
|---|---|
| [The Java agent](https://opentelemetry.io/docs/zero-code/java/agent/) | [What it instruments](https://github.com/open-telemetry/opentelemetry-java-instrumentation/blob/main/docs/supported-libraries.md) has nothing for JAliEn (Java objects over TLS) or MonALISA, so the spans that matter would be our own all the same. For nothing: every JDBC statement, the requests for `/metrics`, figures of the Java machine. Measured with the image's Java (agent 2.34.0, 29 December 2026, a program that does nothing, on a shared machine): **12 s more to start, 360 MB more memory, 5,000 more classes**, a jar of 27 MB |
| `opentelemetry-jdbc`, the library's instrumentation | still `alpha`; a span for each statement with its text, beside ours, which have the rows, the waiting and the refusals |
| The API alone, without `Spans` | its no-op is loaded also where paths are off, and every attribute name would be free to any caller |
| A link from a question to its write only | a write is a path of its own and kept by chance: hence the question's own `write` |

## What it costs

At 190 questions a second against the stand-in, without texts (`tests/test_paths.py`, two runs on CI runners, 29 December 2026):

| | without paths | a share of 0.02 | all |
|---|---|---|---|
| processor, ms a question | 2.44, 3.15 | 2.56, 3.11 | 2.77, 2.99 |
| most memory, MB | 309, 316 | 342, 331 | 337, 359 |
| spans a question | 0 | 0.19, 0.13 | 8.07, 8.07 |
| bytes a question, as sent (OTLP) | 0 | 33, 23 | 1,419, 1,419 |

**What they cost the processor cannot be told from this:** two runs without paths differ by 0.7 ms a question, more than a run with all of them differs from its own without (+0.33 and -0.16 ms). Spans and bytes came out the same, and memory 28 and 43 MB higher with all of them. An ordinary question's own path has 6 spans (JDL, status) or 8 (a trace with its text); its writes and the looks add some 2 a question at that rate, and up to 3 where each answer is written alone. At 20 questions a second that is some 2.5 GB a day as sent, without texts, before whoever keeps them packs them.
