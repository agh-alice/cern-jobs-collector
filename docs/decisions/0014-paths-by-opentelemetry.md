# 14. The way of a question is told as a path, by OpenTelemetry's SDK

2026-12-29, accepted. The fetcher first, then the collector (below).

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

**Whom a span talks to,** for a map of services: `db.system.name`, `db.namespace` (`POSTGRES_DB`) and `db.collection.name` on every span of the database, and `peer.service` on those, on the calls to CERN and on the collectors' batches. Its names are set, not built in: `OTEL_INSTRUMENTATION_COMMON_PEER_SERVICE_MAPPING`, `address=name` with commas between, [the variable of OpenTelemetry's Java agent](https://opentelemetry.io/docs/zero-code/java/agent/instrumentation/), read by us; the addresses are those of `POSTGRES_HOST`, `JALIEN_SERVER` (without its port) and `MONALISA_LOOKUP`. Without it no span has the attribute. [The registry](https://opentelemetry.io/docs/specs/semconv/registry/attributes/peer/) calls `peer.service` deprecated, for `server.service.name` (30 December 2026); [Tempo's map](https://grafana.com/docs/tempo/latest/metrics-from-traces/service_graphs/) is made of `peer.service` and does not know the new one. When it does, set both.

**Labels of the whole program** (`service.namespace`, `service.version`, `deployment.environment.name`) are for `OTEL_RESOURCE_ATTRIBUTES`. They go on spans only, as nothing else is sent by this way.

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

## The collector

It writes some ten batches a minute a pod, and what is worth seeing is where the time of a change goes and what happens when something breaks. The first is answered by two histograms, which outlive the paths: `jobs_collector_change_to_heard_seconds`, from the change at CERN until the collector heard it, and `jobs_collector_heard_to_row_seconds`, from then until its row was committed, both of the rows that `change_to_row_seconds` counts.

**A span for each batch, of the work only**, a path of its own: `write TaskQueue_Jobs_ALICE`, kind `CONSUMER`, with `database write` below it for each statement. Its name and its attributes are those of OpenTelemetry's [process span of a batch](https://opentelemetry.io/docs/specs/semconv/messaging/messaging-spans/) ([attributes](https://opentelemetry.io/docs/specs/semconv/registry/attributes/messaging/), still in development there): `messaging.system.name` `monalisa`, `messaging.operation.name` `write`, `messaging.operation.type` `process`, `messaging.destination.name`, `messaging.batch.message_count`. The convention links each message to the context that made it; CERN's service sends none, so there are no links. How long its changes had waited, the oldest and the newest, since CERN and since they were heard, is said in attributes: a wait that is meant is not slow, and a length is what tail sampling takes for slow.

| Span | When | Status ERROR |
|---|---|---|
| `write TaskQueue_Jobs_ALICE` | a batch: rows new, there already, refused, and what became of `job_info` | `refused` by the database, `job_info_failed` |
| `write failed` | a step of the writer that the database has failed and that has no span of its own, from where the step began; inside a batch the batch's span says it | the class of the exception |
| `write again` | after a break: how many changes, how many rows had been missing | |
| `write owed job_info` | after `job_info` could not be written | |
| `write counts` | CERN's counts of jobs, when there are some | `refused`, or the class of the exception |
| `drop old partitions` | when some were | |
| `ask for another proxy` | a silence: how long, and whether the table had newer changes | `silence` |
| `join the past` | the halves of a past put together: joined, and not to be told apart | |
| `gap` | what the past did not reach back over | `gap` |
| `changes lost`, `changes dropped` | unnamed and not in the table; no room in memory | `unresolved`, `dropped` |
| `changes refused`, `counts refused` | by reason | as the alerts have them |

**Only the writing thread makes spans.** What happens on the watching thread and on MonALISA's threads is only counted there; the writer tells what is new of those counts, at most every 10 s, one span for each sort. So the paths add nothing where MonALISA delivers, nothing grows with what happens, and nothing is done for a single change. The price: such a span has no length and can be 10 s late, more while a statement hangs, and what happens in the last seconds before the end is not told; two requests for another proxy within those 10 s are told as one, the later, while the counter has both. Where the database is away the writer tells them between its tries.

**Never at the cost of the collection**, as above, and:

- Its own `otel` block in the chart, off by default; the slim image has the libraries in `/app/otel`. It records all its paths (`parentbased_always_on`), as they are few.
- **The end.** The shutdown hooks of Java run side by side: one that sent the paths at SIGTERM would shut them down while the collector still writes. So the collector registers none for them, and sends what waits after it has written what it holds, 0.25 s at most, before it halts. It gets the SIGTERM itself (`exec` in the chart).
- **The logging.** MonALISA's library reads its settings into Java's logging at its first use and again whenever the file changes, and [that forgets every level set in the program](https://docs.oracle.com/en/java/javase/11/docs/api/java.logging/java/util/logging/LogManager.html#reset()). So `io.opentelemetry.level = OFF` is in the settings file that the collector writes, too; without it the SDK logs what an export failed with (tried with the library's own class, `tests/java/CollectorLogging.java`). The library's client also installs a security manager where there is none; the image's `policy.all` grants everything, and the paths go out under it (the same test).
- **`-XX:+ExitOnOutOfMemoryError`** ends the collector at any full memory, in the paths too, whatever they catch. What they keep is small and bounded: a queue of 8,192 spans that drops.
- The collector's messages about the database say what the server says without the details, which quote the row it refuses, or what the driver says where no server answers (`Log.said`); everything else is said by its sort.

**What it costs.** Against a real database on a CI runner, 29 December 2026. At 2,500 changes a second, some 57 times CERN's mean, for 20 s (`tests/test_collector_load.py`), one run each:

| | without paths | with paths | with a receiver that stalls |
|---|---|---|---|
| a batch, ms | 13 | 14 | 13 |
| from a change to its row, median and 99%, s | 0.52, 1.00 | 0.52, 1.01 | 0.51, 1.00 |
| processor for the 50,000 changes, s | 0.53 | 0.90 | 0.77 |
| most memory, MB | 145 | 246 | 141 |

The paths cost some 0.02 of a processor at this rate. What they cost in memory these runs do not tell: the Java machine's heap moves by more. A span is 443 bytes as sent, and a batch has two: at ten batches a minute a pod some 13 MB a day, at one batch a second some 77 MB. From the table being free to the end of a collector that holds 14,000 changes it was 0.46 s without paths and with a receiver that is away, refuses, is slow, hangs up or floods, and 0.71 s with one that stalls (`tests/test_collector_paths.py`).

Considered: a span for each change (44 a second a pod, and nothing to see in them that the histograms do not say); spans where MonALISA delivers (on threads that must not block); sending the paths by a hook of their own, as the fetcher does (the last batches' spans would be lost each time).

