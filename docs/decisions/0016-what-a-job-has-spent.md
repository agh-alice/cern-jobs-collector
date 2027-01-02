# 16. What a job has spent is read by us, without three faults of the inherited parser

Status: accepted, 2 January 2027.

**Context.** The rows of `trace` are made by `Trace`, the parser of the inherited collector, so that they are the same as ever ([decision 2](0002-our-own-fetcher.md)). `trace_usage` ([decision 11](0011-the-course-of-cpu-memory-and-disk.md)) has the same lines by a reading of our own, and the two differ. Of the 786,017 traces that ended on 30 December 2026:

| | Traces | What is too small |
|---|---|---|
| **Seven days of core time** (64 cores: 2 hours and 38 minutes). The parser takes no such line, nor such a CPU time | 890, and 53 with the CPU time alone | `walltime`, `cputime`, both efficiencies |
| **The job had run before.** At a resubmission everything is set back but the last CPU time, which is then taken off the new run's | 4,318 | `cputime`, `cpuefficiency`; half of them by 15% and more |
| **The last lines have the same core time.** The parser takes the first of them, the last has the CPU time up to the end | 1,025 | the same, by 0.5% in the middle |

**Decision.** `Spent` reads `walltime`, `cputime`, `aliencpuefficiency` and `cpuefficiency` from the lines as the parser sorts them, by its own pattern and its rules, without these three. Everything else of a row stays the parser's: memory has never been concerned. A line with 1,000,000,000 seconds or more is no time: any user of the Grid can write one.

**What follows.**

- Every row without one of the three is the same as before, to the byte: `tests/java/Units.java` holds 400 made-up traces against the parser itself.
- **On 4,600 real traces of that day** (the parser gave the very numbers of the table for each of them): 3,000 ordinary ones all as before; of 1,200 with one of the three 1,188 have CERN's last value now and 1 another new one, 11 stay as they were; of 400 that ran again and had not been too small, 355 stay, 44 have CERN's last value now and 1 another. It takes 0.3 ms a trace.
- Rows from before 0.14.0 are too small where they were. They can be told by `trace_usage`, whose last value is right.
- What stays: 330 traces of that day have no line with core time above 0, and so no numbers (-1); 21 `walltime` and 181 `cputime` are too large, of jobs that ran again without a line that says so, and count both runs. For a job's last run alone, `trace_usage` is the better source.
- `cputime` can still begin with the CPU time of an earlier job on the same machine: that is in CERN's lines.
