# cern-jobs-collector

Collects data about the jobs of the ALICE experiment at CERN, as they run on the Grid, into a PostgreSQL database. Three programs, one Helm chart, and two images: the fetcher's and the inherited collector's, and a small one for the new collector.

| Program | Listens to or asks | Writes |
|---|---|---|
| **MLClient**, the inherited collector | MonALISA, ALICE's monitoring system: reports of the running jobs of all sites | one row per job: `job_info` |
| **jobs-collector**, the new one | MonALISA: every change of status of every job, and CERN's counts of jobs by site, every two minutes | one row per change: `job_status_changes`; the counts: `job_counts`; with `JOB_INFO` on, one row per job that runs: `job_info`, as MLClient does |
| **job details fetcher** | JAliEn, ALICE's Grid middleware: description (JDL), status and trace of each job | `mon_jdls`, `trace`, and the status in `job_info` |

```mermaid
flowchart LR
  ML[MonALISA] -- events --> C[collector]
  C -- a job exists --> DB[(PostgreSQL)]
  DB -- which jobs lack something --> F[job details fetcher]
  J[JAliEn] -- description, status, trace --> F
  F --> DB
  DB --> N[whoever loads it further,<br/>here agh-alice/datalake-v2]
```

## Status

Released, see the [tags](https://github.com/agh-alice/cern-jobs-collector/tags), and in operation in [datalake-v2](https://github.com/agh-alice/datalake-v2), from which it came. That runs it from this chart since 2026-12-25.

| | |
|---|---|
| job details fetcher | in operation since 2026-12-23 |
| MLClient, the inherited collector | in operation; its source is not here, only its image |
| `jobs-collector`, the new one | on trial beside it since 2026-12-25, from the released chart and its own small image. It takes MLClient's place ([decision 4](docs/decisions/0004-replace-the-inherited-collector.md)): with `JOB_INFO` on the fetcher needs no MLClient ([decision 10](docs/decisions/0010-the-new-collector-writes-job-info.md), [how to switch](docs/operations/collector.md#in-mlclients-place)) |

MLClient and the fetcher still run there from an image that was built in datalake-v2 before the move. The one of this repository takes over in a change of its own, because it restarts both.

## What you need

- PostgreSQL 16 or newer, and a user who may create tables in one database
- a Grid certificate of the ALICE virtual organisation, with its key and passphrase
- Kubernetes for the chart; the Prometheus operator if you want its alerts

## Contents

| | |
|---|---|
| `Makefile` | everything one builds, checks, releases or does in operation: `make` prints the list |
| `src/` | the programs, Java |
| `tests/` | against a stub of CERN's server and a real PostgreSQL, without any way out to the network |
| [`charts/cern-jobs-collector/`](charts/cern-jobs-collector/) | the Helm chart: how to install it |
| [`docs/chart.md`](docs/chart.md) | why the chart is as it is |
| [`docs/architecture.md`](docs/architecture.md) | how it works, and the rules the programs keep to |
| [`docs/decisions/`](docs/decisions/) | why it is built this way |
| [`docs/metrics.md`](docs/metrics.md) | what shows that it does a good job |
| [`docs/operations/`](docs/operations/README.md) | how to run it, and what to do when something breaks |

## Working on it

```bash
make check                              # a minute, needs no image: before every commit
make build && make test test-acceptance # 25 minutes, Linux and Docker
```

`make` fetches what it needs into `build/`, in fixed versions with known checksums; you need Python 3.14, and Docker for the image. GitHub runs the same targets for every pull request. The tests start the image's own Java against a stub of CERN's server and a real PostgreSQL, in a network namespace that has nothing but its own 127.0.0.1. Without that they refuse to run.

What changes something outside your directory, such as `make push`, says what it would do and does it only with `CONFIRM=yes`.

**A release** is image, chart and Git tag with one number:

1. Set `version` and `appVersion` in `charts/cern-jobs-collector/Chart.yaml`, and merge that.
2. Start the workflow [release](.github/workflows/release.yaml) on `main` with that number. It calls `make release`. If it fails on the way, start it again: what is there already is left as it is. A number is never used twice.
3. `make image-public chart-public VERSION=...`: can anybody fetch both without a login? A new package can be private, and then nobody who depends on the chart can render anything.

## Running it

[Install the chart](charts/cern-jobs-collector/README.md), then:

```bash
make status NAMESPACE=... CONTEXT=...   # do the programs work?
make verify NAMESPACE=... CONTEXT=...   # are the jobs complete?
```

Every other step in operation is a target, too: [docs/operations](docs/operations/README.md).

## Be kind to CERN

The fetcher asks a production service of the experiment. It never makes more than 200 requests a second over 8 connections, nor more than 120 a second on average over a day ([decision 8](docs/decisions/0008-the-limit-is-a-mean.md)); it slows down by itself when answers get slow, and can be stopped at once by touching a file. **No test may ever reach a CERN host.** If you run your own copy, use your own certificate, and tell the people who run ALICE's central services.

## License

[GPL-3.0](LICENSE), because the programs are linked with JAliEn: [decision 5](docs/decisions/0005-license-gpl-3.md). MonALISA is under the Apache License 2.0.
