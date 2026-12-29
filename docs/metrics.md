# What shows that they do a good job

Six questions, the same for all programs. **"Missing" means: nobody can answer it.**

| Question | New collector (`jobs_collector_...`) | MLClient | Fetcher (`job_details_...`) |
|---|---|---|---|
| How much gets through? | `changes_total`, `rows_written_total` | only in its log | `requests_total` |
| How complete is it? | what is known to be lost: `gap_seconds_total`, `changes_unresolved_total`, `changes_dropped_total`; against CERN: by hand, below | by hand, below | `recent_share`, of `recent_jobs`; `jobs_waiting`, `jobs_given_up` |
| How correct is it? | `changes_refused_total` says what it did not take; against CERN: by hand, below | **missing** | rows compared with MLClient's: in the tests only; runs overtaken by a later one: `traces_read_again_total`, and the share `make verify` prints |
| How late is it? | `change_to_row_seconds`, and its two parts, `change_to_heard_seconds` and `heard_to_row_seconds` | **missing**: it drops the time of what it hears | `oldest_unasked_seconds` |
| How much room is left? | `changes_waiting`, `oldest_waiting_seconds`, `heap_used_bytes` | queue and busy threads: only in its log | `allowed_requests_per_second` against what is asked; `allowance_requests`, what is left for peaks |
| Is it healthy? | `last_change_timestamp_seconds`, `writes_failed_total`, `reconnects_total`, `/healthz` | rows arriving; the rest **missing** | `/healthz`, `looks_failed_total`, `answer_seconds` |

**Where the time of a change goes** (new collector): `change_to_heard_seconds` from the change at CERN until the collector heard it, `heard_to_row_seconds` from then until its row was committed, both of the same rows as `change_to_row_seconds` (the new ones). The parts add up to the whole but for a clock of ours that is behind MonALISA's or was set while a change waited, and for changes of one millisecond that came apart: a row says only its time, so the first of them stands for all. The first is CERN's way and what lies between: MonALISA's clock and ours, so a clock that is off shows there. The second is ours: up to a second until a batch is taken, then the write; longer when the database is slow or away. A change heard only in the past of a new start or proxy is heard when the past is put together.

**A killed job's trace** can say no end: `job_details_traces_without_an_end_total` counts the rows written of such traces, ended at their last line (the runbook, "A job whose trace says no end"). No alert: CERN kills whole master jobs, some thousands of jobs at once.

**The course of a job's CPU, memory and disk** (table `trace_usage`, unless `fetcher.usage` is off): `job_details_usage_rows_total` and `_lines_total` say what gets through; `_without_lines_total` and `_refused_total` what does not; `make verify` the share of the last day's traces that have a row, and of those rows the share that holds no line.

**The text of each job's trace** (table `trace_text`, unless `fetcher.text` is off; no alert and no dashboard): `job_details_text_rows_total`, with `_plain_bytes_total` and `_packed_bytes_total`, says what gets through, `_masked_total` how many the mask has changed, `_withheld_total{kind}` in how many the search behind it has found something, `_refused_total` what is written without or empty; `text_mean_packed_bytes` against `text_dictionary_packed_bytes` whether a new dictionary is due, as `make verify` says.

**Paths** (off unless an OTLP endpoint is set, the runbooks of [the fetcher](operations/job-details-fetcher.md) and [the new collector](operations/collector.md)): `job_details_path_spans_total` (`jobs_collector_...` for the collector) against `_exported_total{result="sent"}` says whether spans arrive; what is in neither `sent` nor `failed` for long has been dropped by a full queue. They are not there where paths are off, one that turned them off itself included (the log says `paths are off`). They say nothing about the jobs: no alert.

**What CERN's queue says of a job** (`job_info.resubmissions`, `error_code`, `priority`, `price`): `job_details_status_values_total` against `status_jobs_total{listed="true"}` says whether CERN fills them; `make verify` their share among the jobs of the last day that ended.

**job_info**, where the new collector writes it (`JOB_INFO` on): `job_info_rows_written_total`, how many rows; `job_info_jobs_owed`, what it has not got, which is 0 on a good day; `job_info_writes_failed_total`; `job_info_changes_left_out_total`, what is missing from it for good unless the job changes again.

`make status` and `make verify` read them for you; the alerts and what to do then are in the [runbooks](operations/).

**CERN's counts** of the new collector (table `job_counts`, unless `COUNTS` is off):

| | `jobs_collector_counts_...` |
|---|---|
| How much gets through? | `rows_written_total`, `rows_repeated_total` |
| How complete is it? | `refused_total{reason="incomplete"}`: sets of which only a part came (some after a start: the old end of the past); against CERN: `sets` of `sets_expected` in `job_counts_hourly` |
| How correct is it? | `refused_total` of the reasons `malformed`, `not_whole`, `by_database`; `user` must stay 0; the alert `JobsCollectorCountsRefused` |
| How late is it? | `last_timestamp_seconds{of="sites"}` and `{of="all_jobs"}` |
| Is it healthy? | `writes_failed_total`; the alert `JobsCollectorCountsMissing` |

And CERN's own numbers of all jobs, without a label, gone after 10 minutes without a newer one: `alice_jobs_running`, `alice_jobs_waiting`.

## Against CERN, by hand

A program cannot say what it has never heard of. For that one needs a second witness:

- **another listener** to the same stream, for some minutes, compared with the table change by change;
- **the traces**, which the fetcher gets from JAliEn over another way: which jobs ended in these minutes, and does the collector have them?

Look late enough: MLClient has been up to 17 minutes late, and at first that looked like loss. And look at many hours: a quarter of an hour at night showed 99.99% for the new one and 99.7 to 99.9% for MLClient. Another listener hears the same stream, so it cannot show what the stream itself lacks; only the traces can.

| 25 December 2026 | |
|---|---|
| new collector, 3 comparisons with another listener: twice while both pods were killed, once during a new version | 24,732 changes heard, 24,730 in the table; the two were named by the program itself |
| new collector against the traces, 04:05 to 10:30 UTC | 195,890 of 196,080 jobs that ended = 99.90%. 189 of the other 190 are ERROR_EW, set by CERN to hundreds of jobs within seconds; of such changes the stream has only about half |
| MLClient against the status stream, the same hours | 245,938 of 250,871 jobs that started = 98.0%; of those that ran under a minute 58% |
| from a change to its row, new collector | 6 s (median), 11 s (99%) |
