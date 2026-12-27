# 9. A job that reports again has its trace read again

2026-12-25, accepted.

**Situation.** A job can be started again under the same number, mostly after it has failed. The fetcher asked for a trace once, minutes after the job had fallen silent, so a job that then ran again and ended well kept the run time, CPU, memory and host of the failed run. Measured on 2026-12-25: 1.2% of the DONE jobs, 11% of those that had failed first. People train models of run times on these rows. CERN keeps a trace for 5 days after the last change of the master job and all its subjobs.

**Considered**

| | |
|---|---|
| ask for the trace later, when nothing can happen any more | there is no such moment: anybody may start any job again |
| ask the status of DONE jobs again and again | a question for every job, for ever |
| widen a look that runs every 5 seconds | no index may name `last_update`, which MLClient changes some 500 times a second: the look would read the whole table each time |
| **note when the trace was read, and look for later reports** | |

**Decision.** `job_info` gets `trace_read_at` and `status_read_at`, when the question was sent whose answer is in the row. A job with `trace_read_at` before `last_update` is, once silent again, asked about as one without a trace; so is a DONE job whose status was read after its trace, which is a failed job that the hourly check has found DONE. A look of its own finds them every 10 minutes; it reads the whole table, as the measurement of completeness does. The row in `trace` is replaced as a whole by a trace whose last change of status is later, in the statement that moves `trace_read_at`. `trace_read_at` moves only when CERN has answered with a trace, so that it always says how old the row is. The JDL is not asked for again: it does not change when a job is started again (`origJdl` is written once, at submission).

**Consequences**

- A job that only reported late costs one question about its status and one about its trace.
- Rows from before have no note. Those whose last report came more than 30 minutes after their trace ended are read once. Their status is asked for first, as of the others, and their trace once it is a final one. At first the trace was asked for at once. But a job that starts again looks the same: where only changes of status move `last_update` ([decision 10](0010-the-new-collector-writes-job-info.md)) it is silent while it runs, and was asked five times for a trace that had no end yet, and given up until it ended (seen 2026-12-27).
- A later run that is never reported is noticed only when a failed job ends DONE in it, and where CERN no longer has the trace the old row stays. `make traces-out-of-date` lists what may be out of date.
- A trace that is read again is written again into `job_info` even when `trace` does not change.
