# 12. What CERN's queue says of a job is kept with its status

2026-12-27, accepted.

**Situation.** `GetPS`, which gives the fetcher the status of up to 500 jobs at once, answers with the jobs' whole rows of CERN's queue (JAliEn, `TaskQueueUtils.getPS`: `SELECT * FROM QUEUE`). We kept the status and the time of submission and dropped the rest. What may be of use and costs no further request is worth keeping.

**Decision.** Four columns of `job_info`, NULL for rows from before and without a default, as every column added later ([decision 11](0011-the-course-of-cpu-memory-and-disk.md#the-greatest-of-memory-and-disk)):

| Column | CERN's | Where CERN has none, our library says (`Job`, 2022) |
|---|---|---|
| `resubmissions` | `resubmission` | 0, which most jobs really have |
| `error_code` | `error` | -1, kept as NULL |
| `priority` | `priority` | 0 |
| `price` | `price` | 0 |

- **As they come.** 0 is not turned into NULL: the library cannot tell it from a 0 that CERN has, and a mistake here could not be repaired later.
- **With the status, in the same statement.** Every write of a status writes all four, so they are as of `status_read_at`, and an answer to an earlier question replaces none of them.
- **One of them alone writes the row of a job that has ended only.** Of one that runs, the fetcher would else write the row each hour for a price that moves.
- **A row that says DONE is not written again,** by this statement as before it: what these said when it was written stays.

**Whether CERN fills them** shows in operation: `job_details_status_values_total{column}`, how many of the statuses came with each set, against `job_details_status_jobs_total{listed="true"}`; and `make verify`, their share among the jobs of the last day that ended. In JAliEn's source of December 2026 (4f06bf5) a job is submitted with priority 0 and nothing changes it in the queue, so that column may prove to say nothing.

**Consequences**

- The next answer about a job that has ended otherwise than DONE writes its row once, also with the status it has: its columns are still NULL.
- Up to 16 bytes more a row, and no index, as none of them is looked for.
- Whoever loads `job_info` further gets four new columns.
