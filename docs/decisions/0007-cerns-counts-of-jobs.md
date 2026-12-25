# 7. CERN's counts of jobs by site are kept as they come

2026-12-25, accepted.

**Situation.** ALICE's pages of running jobs by site are drawn from numbers that MonALISA publishes every two minutes, and keeps for some 10 hours. We want them, and their history, in several resolutions, to know how many jobs we may have to take. The changes of status that we keep ([decision 6](0006-job-numbers-from-the-status-stream.md)) say what happened to each job, not what CERN counts at a moment.

**What CERN publishes.** Cluster `ALICE_Sites_Jobs_Summary`, a node for each site (and `_TOTALS_`, their sum); cluster `ALICE_Users_Jobs_Summary`, node `_TOTALS_`, for all jobs, also those without a site. The other nodes of the second cluster are users, by name. `X_jobs` is how many jobs are in state X at that moment; `X_jobs_R` how many entered it since the set before, divided by 120, **always by 120, however long that was** (MonALISA's `AliEnFilter`, `AF_SLEEP_TIME`). So `_R` times 120 is the exact number; a value that is not whole within 0.05 is refused.

**Seen on 2026-12-25.**

- A set every 120 s, at most 132 between two. All of a site's values have one time; the sites of one set can differ by a millisecond (6 of 60 sets).
- Live, a set for one node is one result with all its values; in a past, each value is a result of its own. A past asked for again, after listening live, has the same keys (time to the millisecond, node, name) and numbers, none only live or only in the past: seen in three sets.
- A past gets 10,000 values for each subscription in all, not for each name: 71 names of one node reach back 4.7 hours, 2 names of 68 nodes 2.4 hours. Each subscription gets its own 10,000: two on the sites' cluster, one name each, both reached back 4.9 hours. So n names of 68 nodes reach back 10,000 / (68 × n) sets.
- From the filter's source, not measured: a site is sure to get RUNNING, ASSIGNED, STARTED, SAVING and the `_R` of most states; WAITING, ERROR_EW and others of CERN's central services once any site has had one. ERROR_I, ERROR_M and ERROR_W the sites do not send.

**Decision.** The new collector keeps the counts in a table of its own, `job_counts`: one row for each time and site, and one for all jobs as `(all jobs)`, whole numbers of jobs, with views by the hour, by the day and by set.

- **Only what has a column is asked of the sites,** in five predicates of at most six names each, so that each reaches back some 50 minutes; of all jobs, one predicate with every name, so that a new one is heard of. Nothing that names a user is asked for: the predicate itself says `_TOTALS_`, a test holds that, and a result of another node is left out unread.
- **A row is added and never changed.** So a set is written only if nothing shows that it is but a part: every predicate's past reaches further back than it (a past is cut inside a set), it has something from every predicate, and it has all that the set before it of that site had, except `LOST`, which CERN sends only at times. What is only a part is waited for 2 minutes, then left out and counted. A lasting change of what CERN sends costs one set for each site.
- **What did not come is NULL, never 0;** no row where a set is missing. The views say how many sets they have of how many to expect, so that missing time is not read as few jobs.
- **It never disturbs the changes of status.** The counts have their own queue, are written after the changes once a minute on the same connection, with a lock timeout of 1 s, and a failure of theirs is counted and logged. A broken connection is left for the writer of the changes to see, so that it writes again what a replica may not have had.
- **Two collectors write the same rows,** and a new start asks for the last hour.

**What a count means, and what not.**

- `entered_*` leaves out jobs that end before CERN's service first looks at them, and the first set after that service has started is too small. `ERROR_EW` is incomplete there as well.
- A set entered since the set before is a number of jobs, not a rate: the hour's or day's number is the sum of the sets that are there. A set can come up to 132 s after the one before.
- `(all jobs)` is not the sum of the sites: it has the jobs without a site, too.
- If CERN changes its divisor to one of which 120 is a multiple, the numbers would be wrong and look right. Nothing here can tell.

**Consequences.** Some 50,000 rows a day, at about 250 bytes each with the index (measured with made-up numbers): 4 to 5 GB a year. Nothing is deleted. After a start, some hundred sets at the old end of the past are counted as `incomplete`, because one predicate's past reaches further than another's.
