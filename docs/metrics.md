# What shows that they do a good job

Six questions, the same for both programs. **"Missing" means: nobody can answer it today.**

| Question | Collector | Fetcher |
|---|---|---|
| How much gets through? | events a second: only in its log | `job_details_requests_total` |
| How complete is it? | share of CERN's jobs that we have: **missing** | share of the recent jobs that have each detail: `job_details_recent_share`, of `job_details_recent_jobs`; jobs that lack something: `job_details_jobs_waiting`, `job_details_jobs_given_up` |
| How correct is it? | share of rows that agree with CERN: **missing** | rows compared with the older program's: in the tests only |
| How late is it? | time from event to row: **missing** (the event's time is dropped) | `job_details_oldest_unasked_seconds` |
| How much room is left? | queue and busy threads: only in its log | `job_details_allowed_requests_per_second` against what is asked |
| Is it healthy? | rows arriving; its connection to MonALISA and time lost to memory cleaning: **missing** | `/healthz`, `job_details_looks_failed_total`, `job_details_answer_seconds` |

All metrics of the fetcher, and its alerts: [operations/job-details-fetcher.md](operations/job-details-fetcher.md), section 5.
