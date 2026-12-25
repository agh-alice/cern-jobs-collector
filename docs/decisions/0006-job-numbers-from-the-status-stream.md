# 6. The source of job numbers is the status stream

2026-12-25, proposed.

**Situation.** [Decision 4](0004-replace-the-inherited-collector.md) wants a program of our own and left open what it subscribes to. The inherited collector subscribes to one measurement, `instant_cpu_usage`: a job that never sends it does not exist for us. CERN's central service reports every change of status of every job to MonALISA (`TaskQueueUtils.sendJobStatusToML` in JAliEn 2.1.5): cluster `TaskQueue_Jobs_ALICE`, values `jobID` and `statusID`, node = host of the job or `NO_SITE`.

**Measured on 2026-12-25.**

- 29 to 50 changes a second, minutes between 920 and 2,640; never a silent minute. The longest pause between two arrivals in 15 minutes was 10.6 s.
- They arrive 0 to 11 s after they happened. In 24,741 of them: no repeats, none out of order, never two of a job in the same millisecond. UDP is involved, so nothing relies on that.
- A subscription with history gets the last 5,000 changes first. That is a number, not a time: 195 s in that quiet night, about 20 s at 250 changes a second.
- The history comes in halves, `jobID` and `statusID` in results of their own with the same time and node. In one history, 18 of 4,975 pairs of time and node held several jobs, so which status is whose cannot be told there.
- The library drops, when its settings file changes, every subscription that is not listed in it (`Main.notifyAppConfigChanged`). When the connection to a proxy breaks, it takes another by itself (18 s in the one case seen).

**Decision.** The new collector listens to the status stream and keeps every change. Two of it run side by side. Halves are joined only where nothing has to be guessed.

**Consequences.**

- A job exists for us from its first change of status, whether or not it ever runs.
- What one collector misses while it is away, the other one has. A break of both, longer than the last 5,000 changes, loses changes for good.
- The stream says nothing about what a job uses. CPU use stays with the fetcher's trace.
- To find out before it replaces the old one ([decision 4](0004-replace-the-inherited-collector.md)): does the stream name every job the old collector sees, and does it lose messages under load?
