# Runbook: the new collector

It hears from MonALISA every change of status of every ALICE job and adds it to the table `job_status_changes`. Two of it run side by side and write the same rows. It is off by default (`collector.enabled`) and is to take MLClient's place ([decision 4](../decisions/0004-replace-the-inherited-collector.md)); MLClient has a runbook of its own, [mlclient.md](mlclient.md).

## Look, and restart it

```bash
make status NAMESPACE=... CONTEXT=...                                  # the newest change, and what each pod hears and has waiting
make logs PART=collector NAMESPACE=... CONTEXT=...
make metrics PART=collector NAMESPACE=... CONTEXT=...
make collector-restart NAMESPACE=... CONTEXT=... CONFIRM=yes           # after a new database password
```

`status` asks each pod by itself: the rows look well as long as one of them hears. One that has heard nothing for two minutes while the other hears should be deleted, so that it starts anew. One that is only starting or ending, as in every rollout, is no fault as long as another one hears; one that finds no node or no image is.

A restart replaces one pod after the other, so nothing is missed. **Not while the database is away:** what waits in their memory would be gone.

## CERN's counts of jobs

Every two minutes CERN publishes how many jobs run and wait by site, and how many entered each state; the collector keeps that in `job_counts` ([decision 7](../decisions/0007-cerns-counts-of-jobs.md) says what a count means and what not; every column has a comment in the database). To get it as CSV:

```bash
make counts NAMESPACE=... CONTEXT=...                                        # all jobs, the last day, set by set
make counts NAMESPACE=... CONTEXT=... SITE='*' RESOLUTION=1h SINCE=2026-12-25 UNTIL=2026-12-26
```

`RESOLUTION=2m` (the sets as they come), `1h` or `1d`; `SITE=` a site, `'*'` for every site and the total, without it `(all jobs)`; `SINCE=` and `UNTIL=` in any form PostgreSQL reads, UTC without a zone. Without `SINCE=`: a day, 7 days or 90 days. The CSV goes to standard output; which cluster is asked goes to the other one. It only reads.

In an hour or day, `sets` below `sets_expected` means missing time, not few jobs. An empty value was not sent, which is not 0.

`COUNTS: "off"` in `collector.settings` turns them off, with a restart of the pods; the changes of status go on as before.

## When an alert fires

| Alert | Means | What to do |
|---|---|---|
| `JobsCollectorGone` | none is running for 5 minutes | get one up soon. MonALISA repeats only the last 5,000 changes, and what is older is lost |
| `JobsCollectorDeaf` | neither has heard of any job for 5 minutes (one that has just started counts from its start). The longest pause measured was 11 seconds, and each has tried other proxies by itself | see in the logs whether they connect. If they do, MonALISA itself is silent: compare with MLClient, then ask ALICE's central services |
| `JobsCollectorAlone` | fewer than two have heard something in the last 2 minutes, for 15 minutes | nothing is lost yet, but the next restart would leave a gap. See why the other one does not run or hears nothing |
| `JobsCollectorBehind` | changes have waited for 3 minutes to be written | look after the database. **Do not restart the programs:** what waits is in their memory only |
| `JobsCollectorRefuses` | changes were left out: refused by the database, unreadable, or too old | the log of the pod says which and why |
| `JobsCollectorGap` | what happened in a break is lost: the past did not reach back over it, or has changes whose status it cannot tell | the log says from when to when. Nothing brings it back; tell whoever uses the table, and look why both were away |
| `JobsCollectorDrops` | no room left in memory, changes are dropped | bring the database back at once. If only one drops them, the other one has them |
| `JobsCollectorCountsMissing` | CERN's counts have not reached the table for 30 minutes, while changes are heard | the log says why: "takes no counts" names the database's answer; "only a part" means MonALISA's summaries come incomplete; neither: none come, CERN's service that makes them is silent. MonALISA keeps them for some hours, a new start asks for the last hour |
| `JobsCollectorRestless` | one has changed its proxy more than six times in an hour, because it heard nothing | if the other one is well, delete this pod; if both do it, see `JobsCollectorDeaf` |

The metrics are `jobs_collector_*`, on port 9405, with `/healthz` (its threads turn; neither the database nor CERN count) and `/readyz` (it has heard something and reached the database once, and stays so: a pod that says it is not ready may be taken away, with all that waits in its memory).

## In datalake-v2

**On trial since 2026-12-25, beside MLClient.** Since about 07:00 UTC of that day it runs from the released chart, version 0.2.0 with the image `0.2.0-collector`, still applied by hand and not by Argo CD: the label `trial-of` says so. What was measured is in [metrics.md](../metrics.md) and in [architecture.md](../architecture.md).

**The takeover** is a change in datalake-v2: `cern-jobs-collector.collector.enabled` in `envs/prod/orchestration/values.yaml`, with its twin `collector.enabled` in `envs/prod/storage/values.yaml`, which lets it into the database.

- **Nothing should restart.** The trial has the names, the selector and the pod template that the chart renders there. Argo CD finds the objects and makes them its own.
- What changes: Argo CD puts back what is changed by hand from then on, and the alerts above and the scraping by Prometheus begin. The trial has neither, because whoever applied it may not create them.
- What is left of the trial and has to be removed by hand afterwards: the ConfigMap `jobs-collector-classes`, the label `trial-of`, and the network policy `landing-from-jobs-collector` in `datalake-storage`. The order and the commands: [its page there](https://github.com/agh-alice/datalake-v2/blob/main/docs/runbooks/mlclient.md).

MLClient stays on. The fetcher takes its work from `job_info`, which only MLClient writes.
