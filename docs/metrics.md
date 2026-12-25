# What shows that they do a good job

Six questions, the same for all programs. **"Missing" means: nobody can answer it.**

| Question | New collector (`jobs_collector_...`) | MLClient | Fetcher (`job_details_...`) |
|---|---|---|---|
| How much gets through? | `changes_total`, `rows_written_total` | only in its log | `requests_total` |
| How complete is it? | what is known to be lost: `gap_seconds_total`, `changes_unresolved_total`, `changes_dropped_total`; against CERN: by hand, below | by hand, below | `recent_share`, of `recent_jobs`; `jobs_waiting`, `jobs_given_up` |
| How correct is it? | `changes_refused_total` says what it did not take; against CERN: by hand, below | **missing** | rows compared with MLClient's: in the tests only |
| How late is it? | `change_to_row_seconds` | **missing**: it drops the time of what it hears | `oldest_unasked_seconds` |
| How much room is left? | `changes_waiting`, `oldest_waiting_seconds`, `heap_used_bytes` | queue and busy threads: only in its log | `allowed_requests_per_second` against what is asked |
| Is it healthy? | `last_change_timestamp_seconds`, `writes_failed_total`, `reconnects_total`, `/healthz` | rows arriving; the rest **missing** | `/healthz`, `looks_failed_total`, `answer_seconds` |

`make status` and `make verify` read them for you; the alerts and what to do then are in the [runbooks](operations/).

**CERN's counts** of the new collector (table `job_counts`, unless `COUNTS` is off):

| | `jobs_collector_counts_...` |
|---|---|
| How much gets through? | `rows_written_total`, `rows_repeated_total` |
| How complete is it? | `refused_total{reason="incomplete"}`: sets of which only a part came (some hundred after a start: the old end of the past); against CERN: `sets` of `sets_expected` in `job_counts_hourly` |
| How correct is it? | `refused_total` of the reasons `malformed`, `not_whole`, `by_database`; `user` must stay 0 |
| How late is it? | `last_timestamp_seconds` |
| Is it healthy? | `writes_failed_total`; the alert `JobsCollectorCountsMissing` |

And CERN's own numbers of all jobs, without a label, gone after 10 minutes without a newer one: `alice_jobs_running`, `alice_jobs_waiting`.

## Against CERN, by hand

A program cannot say what it has never heard of. For that one needs a second witness:

- **another listener** to the same stream, for some minutes, compared with the table change by change;
- **the traces**, which the fetcher gets from JAliEn over another way: which jobs ended in these minutes, and does the collector have them?

Look late enough: MLClient has been up to 17 minutes late, and at first that looked like loss.

| 25 December 2026 | |
|---|---|
| new collector, 3 comparisons with another listener: twice while both pods were killed, once during a new version | 24,732 changes heard, 24,730 in the table; the two were named by the program itself |
| new collector against the traces, two times 15 minutes | 9,702 of 9,703 jobs |
| MLClient against the status stream | 99.66% of 13,624 jobs that started, 99.92% of 5,997 that ended on a machine; what it lacks ran for a minute or two |
| from a change to its row, new collector | 6 s (median), 11 s (99%) |
