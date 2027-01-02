# Why the chart is as it is

The settings are explained in [`values.yaml`](../charts/cern-jobs-collector/values.yaml), and what a line is for stands beside it in the templates. Here is what would be too long there.

## MLClient runs as its original does

The collector in operation, `mlclient` in the chart, is an inherited program, and we have no exact source of it ([decision 4](decisions/0004-replace-the-inherited-collector.md)). So the reference is the Deployment that has been running on another cluster for years ("the original"), read there on 2026-12-22. **It is not the Helm chart in `agh-alice/MLClient_postgres`:** that one lists six sites, 2 CPUs and 4 GiB and starts `run.sh`; the original listens to every site, has 16 CPUs and 26 GiB, and bypasses `run.sh` with a command line of its own.

The same as there: image, command line, sites, memory limit, one replica, `Recreate`, the certificate at `/root/certs`, and root as the user, because it writes `/root/.globus`.

Different on purpose:

| | Why |
|---|---|
| `-XX:+DisableExplicitGC` | a thread of its database library (`DBConnectionWrapper$CleanupThread`) asked for a full cleaning of the memory every 5 to 8 seconds, and each stopped the program for 3 seconds: 42% of the time on 2026-12-23 |
| the container `watch`, and a liveness probe that goes by it | after a failed login or a failover of the database it stops writing for good, without a word, while its pod looks healthy and even keeps idle connections |
| `sslmode=disable` as the driver's default | with TLS its connections take 100 ms each, one at a time, and it could not keep up. The file lies in `/app/bin/org/postgresql/` because the driver looks for it on the class path, `bin:lib/*` |
| the init container `schema` | the image makes `mon_jdls` without any index. Whoever deletes old jobs would read the whole table, the largest of all, for every batch; in the original an index was added by hand. `seq` says which description of a job came last |
| the password comes from a Secret | in the original it stands in the Deployment |
| `imagePullPolicy: IfNotPresent` | the image is named by its digest, and `Always` would spend Docker Hub's allowance for anonymous users at every restart |
| the CPUs | see below |

It gets the passphrase through its environment and the certificate and key as files, and only these two: the passphrase has no business as a file.

## Resources of MLClient

| | Requested | Limit | Why |
|---|---|---|---|
| Memory | 20 GiB | 26 GiB | its Java heap is 16 GiB from the start (`-Xms16G`), and Java needs more beside it. The limit is the original's, which was seen at 10.7 GiB |
| CPU | 4 | 14 | the original used 8.1 on average, in 43.7 hours, and was held back by its limit of 16 at times. With `DisableExplicitGC` ours stayed below 2.1 for 99% of two hours. A request of 16 can never be met on a node with 16. The limit is less than a whole node of ours, because others run there, too |

It can have 43 connections to the database at once (10 as a rule), and changes about 530 rows a second.

## The new collector

`collector` in the chart, off by default, is the program that is to take MLClient's place ([decision 4](decisions/0004-replace-the-inherited-collector.md)). Nothing keeps the two from running side by side: that is how it has to show that it misses nothing. It only listens, so it gets neither the certificate nor the passphrase. Its name is `jobs-collector` whatever the release is called, so that nobody mistakes one for the other.

- **Two pods, always.** After a break MonALISA repeats only the last 5,000 changes, at high load some 20 seconds, so one program alone cannot close its own gap. Both write the same rows, and the key of the table makes that harmless. Hence a new pod before an old one goes, and rather not both on one node.
- **A budget keeps one of them while a node is emptied, unless neither is ready** ([`unhealthyPodEvictionPolicy: AlwaysAllow`](https://kubernetes.io/docs/tasks/run-application/configure-pdb/)). A pod that has been ready stays so while the database is away, because what waits in its memory would be gone with it. A new one that has never reached the database is not ready, and the policy lets it go.
- **The fetcher needs a program that writes `job_info`**: MLClient, or the new collector with `JOB_INFO` on. It takes its work from that table; beside a new collector that only writes `job_status_changes` it would run and find nothing, without a word, so the chart refuses it.
- **`JOB_INFO` on needs the fetcher**, whose pod prepares the table: its init container makes the tables where MLClient never was, and `site_names`, and lets `site` be NULL. The collector's own pods do not wait for any of that: a collector must start and write its changes whatever `job_info` is.
- **The fetcher's pod has a container `ask`** that does nothing but have `psql` and the login: from it `make status`, `verify` and the others ask the database, with MLClient or without.
- **`fetcher.usage`, on by default,** keeps the course of each job's CPU, memory and disk in `trace_usage` ([decision 11](decisions/0011-the-course-of-cpu-memory-and-disk.md)). The table is made at the fetcher's start whether it is on or off.
- **`fetcher.text`, on by default,** keeps the text of each job's trace in `trace_text`, masked and packed ([decision 13](decisions/0013-the-text-of-the-traces.md)). The tables are made at the fetcher's start whether it is on or off, and stay empty until somebody makes a dictionary.
- **`fetcher.otel` and `collector.otel`, empty of an endpoint by default,** take OpenTelemetry's variables for the paths of each program ([decision 14](decisions/0014-paths-by-opentelemetry.md)). Without `OTEL_EXPORTER_OTLP_ENDPOINT` (or the one for traces) none of them is given to the pod. No other name fits there.
- **`MALLOC_ARENA_MAX=2` in the new collector.** Measured on 31 December 2026, 19 hours after a start: 360 MB resident, of them 66 MiB of Java's heap and 187 MiB in 127 pools of glibc, which gives every thread one, up to 8 for each processor of the node; MonALISA's library has some eighty threads. They grew by 3 to 5 MiB an hour, the heap in use did not. A small number is what others set for Java in containers ([Heroku](https://devcenter.heroku.com/articles/tuning-glibc-memory-behavior), [VMware's buildpack](https://knowledge.broadcom.com/external/article/297620/java-application-gets-out-of-memory-exit.html)); the price, threads that wait for each other to allocate, is nothing at ten batches a minute. The fetcher's memory is level, so it has no such line.
- **Without MLClient the fetcher gets `RUNNING_ASK_SECONDS=3600`**, and leaves a job that is seen to run alone for an hour: the new collector tells its end.

## The images

| | |
|---|---|
| The new collector's: `eclipse-temurin:11-jre-noble`, digest `f2b938d7…` | Java 11.0.33.1 on Ubuntu 24.04, plus our classes, `conf/policy.all`, seven jars of MLClient's image and the three files of [decision 15](decisions/0015-classes-from-the-image.md) (`Dockerfile`, target `collector`), pushed as `<tag>-collector`. A node has about a third as much to pull as for the large image, which on 2026-12-25 took one 17 minutes; so long only one collector heard. Java stays 11: the libraries are of 2018 and use the security manager. Pinned by digest ([Docker's advice](https://docs.docker.com/build/building/best-practices/)): a new one is a change here |
| Base of the large one: `groundnuty/mlclient`, digest `6a254de3…` | the tag `66ff27d`, pushed on 2025-10-29, for linux/amd64 only. It is what the original runs, **not** the `0.1.6` that its old chart names |
| OpenTelemetry's Java libraries 1.69.1 | in `/app/otel` of both images, on the class paths of the fetcher and of the new collector: 14 jars from Maven Central, each with its checksum in the `Dockerfile`, 1.5 MB. They are loaded only where paths are on ([decision 14](decisions/0014-paths-by-opentelemetry.md)) |
| `kubectl` v1.37.4 | one minor release apart from the cluster is supported. It has no shell |
| `x509-certificate-exporter` v4.2.7 | the digest was read in two ways that agree, from the registry and from quay.io's list of tags. The project signs its images with cosign; that was not checked |
| `postgresql` 16.16 | the chart's default, only for its `psql`. Best the image your database runs from, so that `psql` and the server cannot drift apart: `psql.image`. Ours is on 19 since 2026-12-25 and has set it so |

## The certificate watch

It exists beside the alerts of the programs because nothing renews the certificate by itself, and an expired one shows only when JAliEn does not answer any more. It has no access to Kubernetes: the kubelet puts the certificate, and only that, into its volume. Two of its alerts say that the watch itself is blind: silence must never read as "fine".

## Names, labels and selectors

- **Every part can be given its whole name** (`fullnameOverride`), and its pods carry it as the label `app`. A Deployment's selector cannot be changed, so an installation that was there before the chart has to keep both.
- **The [recommended labels](https://helm.sh/docs/chart_best_practices/labels/) are on the objects, not on the pods.** `helm.sh/chart` holds the chart's version: on a pod it would restart every program with every new version of the chart.
- **Nothing restarts the programs when a Secret changes.** They read certificate and password only when they start: `docs/operations/` says when to restart what.

## What it does not do

- It makes no Secret and knows no External Secrets: how a Secret comes about is your matter.
- It does not restrict outgoing connections: MonALISA uses ports that change.
- It makes no database, and does not watch it. Whether rows arrive is best watched there: a program that is not running sends no metrics.

## In datalake-v2

The chart is a dependency of its orchestration chart since 2026-12-25, and was a part of it before. What stays there:

- The two Secrets, `mlclient-grid` and `landing-mon-user`, by External Secrets.
- The database. `database.host` is `<name of its cluster>-rw.datalake-storage.svc`, a name that CloudNativePG makes; `database.user` has to be the owner given there.
- The switches that let the programs in: its network policy goes by their label `app`, so if a name changes here, it has to change there.
- The alerts `LandingWritesStalled` and `LandingFetchesStalled`, which watch from the database.
- A network policy that denies all incoming connections of the namespace. It covers MLClient's pod, for which the chart has none.

The move restarted nothing: in all environments the chart rendered the same objects as the copy before it, except for labels, the texts of alerts and comments, none of them in a pod or a selector. A script compared them, `tests/same_as_datalake.py`, until version 0.1.0; it is in the history.
