# Runbook: the new collector

It hears from MonALISA every change of status of every ALICE job and adds it to the table `job_status_changes`. Two of it run side by side and write the same rows. It is off by default (`collector.enabled`) and takes MLClient's place ([decision 4](../decisions/0004-replace-the-inherited-collector.md)); MLClient has a runbook of its own, [mlclient.md](mlclient.md).

With `JOB_INFO: "on"` in `collector.settings` (off by default) it also writes `job_info`, from which the [job details fetcher](job-details-fetcher.md) takes its work ([decision 10](../decisions/0010-the-new-collector-writes-job-info.md)): a row for each job that has started or was on a machine, and a new `last_update` with every change of it, in the statement that adds the changes.

## In MLClient's place

The fetcher has to be on: its pod makes `job_info` and the other two tables where MLClient never was, and lets `job_info.site` be NULL. The chart refuses anything else.

**Switch**, in one change of the values:

```yaml
collector: {enabled: true, settings: {JOB_INFO: "on"}}
mlclient: {enabled: false}
```

MLClient and its daily restart go, and with them its watch and liveness probe. No alert of this chart goes with it, as it had none of its own; the certificate watch and its alerts stay, as the fetcher keeps using the certificate; `JobsCollectorJobInfo` and `JobsCollectorJobInfoDrops` watch what MLClient's watch did. The fetcher's pod is made anew, and from then on leaves a job that is seen to run alone for an hour. Until its first step has run, the collectors cannot write `job_info` where it is MLClient's: they remember the jobs and write them when it has (`jobs_collector_job_info_writes_failed_total` counts the tries). What no program hears while the pods change is not brought back.

Then look:

```bash
make status NAMESPACE=... CONTEXT=...   # job_info's newest report is seconds old, and no pod has jobs waiting for it
make verify NAMESPACE=... CONTEXT=...   # an hour later: are the jobs complete?
```

**Back**, at any time: `mlclient.enabled: true`. Nothing has to be converted: MLClient writes its rows as it did, into a table whose `site` may now be NULL. `JOB_INFO` may stay `on`, then both write, or go `off`. While the new collector writes `job_info`, MLClient's watch sees rows arriving whether or not MLClient writes any: it would not restart a dead one, and nobody would depend on it. The fetcher asks about running jobs as before again. With `JOB_INFO` off too, the end of a job that MLClient does not hear is found by asking, up to an hour late.

**When job_info cannot be written**, the changes go on without it, and the jobs wait in the memory of the pods, a million in each at most. The log says once what the database answers, and again when the table is written again. Somebody who holds the table, a right that is missing, a `site` that may not be NULL: see to that, and leave the pods running. A statement that runs out of its 20 s, or a wait for a lock that does not name `job_info`, is not taken for its doing: then the changes wait, too (`JobsCollectorBehind`).

## Look, and restart it

```bash
make status NAMESPACE=... CONTEXT=...                                  # the newest change, and what each pod hears and has waiting
make logs PART=collector NAMESPACE=... CONTEXT=...
make metrics PART=collector NAMESPACE=... CONTEXT=...
make collector-restart NAMESPACE=... CONTEXT=... CONFIRM=yes           # after a new database password
```

`status` asks each pod by itself: the rows look well as long as one of them hears. One that has heard nothing for two minutes while the other hears should be deleted, so that it starts anew. One that is only starting or ending, as in every rollout, is no fault as long as another one hears; one that finds no node or no image is. With `JOB_INFO` on it also says whether a pod has jobs that `job_info` has not got.

A restart replaces one pod after the other, so nothing is missed. **Not while the database is away:** what waits in their memory would be gone.

## Where the time goes, and what happened

`jobs_collector_change_to_row_seconds` is the whole way of a change; its parts are `change_to_heard_seconds`, CERN's way and the two clocks, and `heard_to_row_seconds`, ours: up to a second until a batch is taken, then the write. Much in the first and the rows are late before we have them; much in the second and it is the database (`write_seconds`, `changes_waiting`).

**Paths** (traces of OpenTelemetry) say the same for one batch, and say what has happened when something breaks ([decision 14](../decisions/0014-paths-by-opentelemetry.md#the-collector) has the spans). Off until the chart has an endpoint, for OTLP over HTTP:

```yaml
collector:
  otel:
    OTEL_EXPORTER_OTLP_ENDPOINT: http://otel-collector.monitoring.svc.cluster.local:4318
```

The service is `jobs-collector`. `status = error` finds what failed or was lost, with its sort in `error.type`; a batch is `write TaskQueue_Jobs_ALICE`, how long its changes had waited is in `alice.changes.oldest_waited_seconds`. The log says once when the receiver stops taking them and once when it takes them again, and `path_spans_exported_total{result="failed"}` counts what was lost. A receiver that is away, refuses, is slow or stalls costs spans only (`tests/test_collector_paths.py`). Spans that are not yet sent when a pod is killed are lost; at a proper end they are sent after the writing. No span has a job's number, a host, a user or the message of an error.

## CERN's counts of jobs

Every two minutes CERN publishes how many jobs run and wait by site, and how many entered each state; the collector keeps that in `job_counts` ([decision 7](../decisions/0007-cerns-counts-of-jobs.md) says what a count means and what not; every column has a comment in the database). To get it as CSV:

```bash
make counts NAMESPACE=... CONTEXT=...                                        # all jobs, the last day, set by set
make counts NAMESPACE=... CONTEXT=... SITE='*' RESOLUTION=1h SINCE=2026-12-25 UNTIL=2026-12-26
```

`RESOLUTION=2m` (the sets as they come), `1h` or `1d`; `SITE=` a site, `'*'` for every site and the total, without it `(all jobs)`; `SINCE=` and `UNTIL=` in any form PostgreSQL reads, UTC without a zone. Without `SINCE=`: a day, 7 days or 90 days. The CSV goes to standard output; which cluster is asked goes to the other one. It only reads.

In an hour or day, `sets` below `sets_expected` means missing time, not few jobs. An empty value was not sent, which is not 0. For peaks there are `entered_started_max`, `entered_done_max` and `entered_any_error_max`: the greatest number in one set, which is two minutes.

After a start what the past brings is written some minutes later: the first set of a site is waited for in case more of it comes.

`COUNTS: "off"` in `collector.settings` turns them off, with a restart of the pods; the changes of status go on as before.

## When an alert fires

| Alert | Means | What to do |
|---|---|---|
| `JobsCollectorGone` | none is running for 5 minutes | get one up soon. MonALISA repeats only the last 5,000 changes, and what is older is lost |
| `JobsCollectorDeaf` | neither has heard of any job for 5 minutes (one that has just started counts from its start). The longest pause measured was 11 seconds, and each has tried other proxies by itself | see in the logs whether they connect. If they do, MonALISA itself is silent: compare with ALICE's own monitoring pages (or MLClient, where it runs), then ask ALICE's central services |
| `JobsCollectorAlone` | fewer than two have heard something in the last 2 minutes, for 15 minutes | nothing is lost yet, but the next restart would leave a gap. See why the other one does not run or hears nothing |
| `JobsCollectorBehind` | changes have waited for 3 minutes to be written | look after the database. **Do not restart the programs:** what waits is in their memory only |
| `JobsCollectorRefuses` | changes were left out: refused by the database, unreadable, or too old | the log of the pod says which and why |
| `JobsCollectorGap` | what happened in a break is lost: the past did not reach back over it, or has changes whose status it cannot tell | the log says from when to when. Nothing brings it back; tell whoever uses the table, and look why both were away |
| `JobsCollectorMemory` | for half an hour more than 70% of the memory of one has been taken | do changes wait? Then look after the database, and do not restart the program. If none wait, something grows that should not: delete this pod if the other one hears |
| `JobsCollectorJobInfo` | for 10 minutes jobs have waited for `job_info`, or jobs were heard to start, run or save and no row was written, as with an image that knows no `JOB_INFO` (only with `JOB_INFO` on). Critical where MLClient is off, as nobody else writes the table then; else a warning | the log says what the database answers: see "When job_info cannot be written" above. **Do not restart the programs:** what waits is in their memory. No row at all and no error: the rule of which jobs get one names none any more, so CERN's numbers of the states have changed |
| `JobsCollectorJobInfoDrops` | a million jobs wait for `job_info`, the rest is left out | get `job_info` written. What is left out gets its row only with a later change |
| `JobsCollectorDrops` | no room left in memory, changes are dropped | bring the database back at once. If only one drops them, the other one has them |
| `JobsCollectorCountsMissing` | CERN's counts, of the sites or of all jobs, have not reached the table for 30 minutes, while changes are heard | the log says why: "takes no rows": the database is away; "takes no counts" names its answer for them; "only a part": MonALISA's summaries come incomplete; none of these: none come, CERN's service that makes them is silent. MonALISA keeps them for some hours, a new start asks for the last hour |
| `JobsCollectorCountsRefused` | some of CERN's counts were not kept: refused by the database, not whole or unreadable, too many waiting, or about a user | the log of the pod says which and why. About a user: it is never asked for, so look at the subscription at once |
| `JobsCollectorRestless` | one has changed its proxy more than six times in an hour, because it heard nothing | if the other one is well, delete this pod; if both do it, see `JobsCollectorDeaf` |

With `JOB_INFO` on, `jobs_collector_job_info_rows_written_total` counts the rows of `job_info` written (by whichever pod added the change first), `job_info_writes_failed_total` the tries that failed, `job_info_jobs_owed` the jobs that wait, and `job_info_changes_left_out_total` what found no room.

The metrics are `jobs_collector_*`, on port 9405, with `/healthz` (its threads turn; neither the database nor CERN count) and `/readyz` (it has heard something and reached the database once, and stays so: a pod that says it is not ready may be taken away, with all that waits in its memory).

## In datalake-v2

**Since 2026-12-25,** from the chart like the other two programs: Argo CD owns it, Prometheus scrapes it, and the alerts above are on. **Since 2026-12-27, 10:09 UTC, it writes `job_info`;** 36 minutes later 23,829 of 23,829 jobs that had run were in it. Whether MLClient still runs beside it stands in `envs/prod/orchestration/values.yaml` there, `cern-jobs-collector.mlclient.enabled`. What was measured is in [metrics.md](../metrics.md) and in [architecture.md](../architecture.md).

It has two switches, changed together: `cern-jobs-collector.collector.enabled` in `envs/prod/orchestration/values.yaml`, and `collector.enabled` in `envs/prod/storage/values.yaml`, which lets it into the database. Its image is named by its digest under `cern-jobs-collector.collector.image`, apart from the other two programs', so a new one does not restart them. Argo CD puts back what is changed by hand.

**To switch MLClient off there:** `cern-jobs-collector.mlclient.enabled: false` in orchestration and `mlclient.running: false` in storage, in one change. **Leave `mlclient.enabled` in `envs/prod/storage/values.yaml` as it is:** it declares the database user and its password ([mlclient.md, Switching it off](mlclient.md#switching-it-off)).

The storage chart's `LandingWritesStalled` counts what only MLClient does, a report of each running job every two minutes, and goes with it ([two alerts that watch from the database](job-details-fetcher.md#two-alerts-that-watch-from-the-database)). `JobsCollectorGone`, `Deaf`, `Behind` and `JobInfo` say more about this program.

Until then MLClient stays on, and the fetcher takes its work from what MLClient writes.
