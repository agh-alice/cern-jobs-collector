# 4. Replace the inherited collector

2026-12-25, accepted; the new one is on trial since that day.

**Situation.** The collector in operation was written in 2022 and has grown since. Without fetching details, which decision 2 took from it, little of it is still used. What it does not do well:

1. It hears only of jobs that report one measurement, `instant_cpu_usage`.
2. It stores when it wrote a row, not when the event happened.
3. It has practically no tests and no metrics, and its exact source is in no commit.
4. After one failed login to the database it stops for good, without a word. A watchdog restarts it.

Speed is not a reason: on 2026-12-25 it wrote 6,343 events a second for 49 seconds after a restart. We expect to need 2,750 at five times today's load.

**Proposal.** A small program of our own on the MonALISA client library: listen, collect, write in batches, report its metrics.

**How we get there.** Measure first what the old one misses. Then both run beside each other, the new one writing into a table of its own, until it has demonstrably seen every job the old one saw. Only then the switch; the way back is the old image.

**What to subscribe to** is [decision 6](0006-job-numbers-from-the-status-stream.md).

**Found on the way, 2026-12-25.** MLClient is up to 17 minutes late, and it has 98.0% of the jobs that ran (04:05 to 10:30 UTC, 250,871 jobs). What it lacks are short ones: 42% of those that ran under a minute, 0.2% of those that ran longer than half an hour. By day there are more of them than by night.

**Before the switch**
1. 24 hours of both side by side.
2. The new one writes `job_info`, too, and whoever loads that table agrees with what changes in it: `last_update`, `site`, which jobs.
3. MLClient also keeps the CPU use of each job over time. Whoever wants that says so before it goes.
