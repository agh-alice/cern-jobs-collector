# 6. The source of job numbers is the status stream

2026-12-25, accepted, on trial since 2026-12-25.

**Situation.** [Decision 4](0004-replace-the-inherited-collector.md) wants a program of our own and left open what it subscribes to. The inherited collector subscribes to one measurement, `instant_cpu_usage`: a job that never sends it does not exist for us. CERN's central service reports every change of status of every job to MonALISA (`TaskQueueUtils.sendJobStatusToML` in JAliEn 2.1.5): cluster `TaskQueue_Jobs_ALICE`, values `jobID` and `statusID`, node = host of the job or `NO_SITE`.

**Measured on 2026-12-25.**

- 29 to 50 changes a second, minutes between 920 and 2,640; never a silent minute. The longest pause between two arrivals in 15 minutes was 10.6 s.
- They arrive 0 to 11 s after they happened. In 24,741 of them: no repeats, none out of order, never two of a job in the same millisecond. UDP is involved, so nothing relies on that.
- A subscription with history gets the last 5,000 changes first. That is a number, not a time: 195 s in that quiet night, about 20 s at 250 changes a second.
- The history comes in halves, `jobID` and `statusID` in results of their own with the same time and node. In one history, 18 of 4,975 pairs of time and node held several jobs, so which status is whose cannot be told there.
- The library drops, when its settings file changes, every subscription that is not listed in it (`Main.notifyAppConfigChanged`). When the connection to a proxy breaks, it takes another by itself (18 s in the one case seen).

**The new collector live, 2026-12-25.**

- Does the stream name every job? Nearly. Of 196,080 jobs whose last change, by CERN's own trace fetched later over another way, fell into 04:05 to 10:30 UTC, it named 195,890 = 99.90%; the times agree within 1 s for 99%.
- **It lacks changes that CERN makes to many jobs at once.** 189 of the 190 are ERROR_EW, set to hundreds of jobs within seconds; of 1,099 such last changes the stream has fewer than half, of 185,937 to DONE all but 132. It comes by UDP, and a burst is where that loses messages; likely, not shown. No collector can hear what is not sent, and a second one does not help. The fetcher's question for the status finds it.
- The inherited collector, in the same hours, has 98.0% of the jobs that started; it lacks the short ones.
- The database was out of reach for 23 minutes from the program's first start. It kept 87,713 changes and had all of them written within ten seconds once the database was there. A second one, started later, had 27,020; every one was in the table already.
- Both were killed at once (`--grace-period=0 --force`) and were ready again after 42 and 47 s. An independent listener heard 8,888 changes in the 190 s around it; the table has exactly the same 8,888. That has its limit: the past closes the gap but for what is ambiguous.
- Of the 5,000 changes of a past, 25 could not be told apart in a quiet hour, and 688 (31 pairs of time and node) while many jobs were being submitted. 1,736 more shared a time and node with others and one status (up to 82 jobs, parts of one job that was split): those are joined, as there is nothing to guess.

**Decision.** The new collector listens to the status stream and keeps every change. Two of it run side by side. Halves are joined only where nothing has to be guessed; what is left over and not in the table is counted and told.

**Consequences.**

- A job exists for us from its first change of status, whether or not it ever runs.
- What one collector misses while it is away, the other one has. A break of both, longer than the last 5,000 changes, loses changes for good.
- The stream says nothing about what a job uses. CPU use stays with the fetcher's trace.
- The last status of a job is not certain from the stream alone. Whoever needs it asks JAliEn again about jobs that seem to go on for too long.
- The stream can take the old collector's place as the source of job numbers ([decision 4](0004-replace-the-inherited-collector.md)). Still open: whether it loses messages under load.
