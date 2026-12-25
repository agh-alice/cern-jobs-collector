# 4. Replace the inherited collector

2026-12-25, proposed.

**Situation.** The collector in operation was written in 2022 and has grown since. Without fetching details, which decision 2 took from it, little of it is still used. What it does not do well:

1. It hears only of jobs that report one measurement, `instant_cpu_usage`.
2. It stores when it wrote a row, not when the event happened.
3. It has practically no tests and no metrics, and its exact source is in no commit.
4. After one failed login to the database it stops for good, without a word. A watchdog restarts it.

Speed is not a reason: on 2026-12-25 it wrote 6,343 events a second for 49 seconds after a restart. We expect to need 2,750 at five times today's load.

**Proposal.** A small program of our own on the MonALISA client library: listen, collect, write in batches, report its metrics.

**How we get there.** Measure first what the old one misses. Then both run beside each other, the new one writing into a table of its own, until it has demonstrably seen every job the old one saw. Only then the switch; the way back is the old image.

**Open.** What to subscribe to, and whether MonALISA can tell us of jobs that never report a measurement.
