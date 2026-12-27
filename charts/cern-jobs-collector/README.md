# Helm chart cern-jobs-collector

Collects data about the Grid jobs of the ALICE experiment into a PostgreSQL database. What the programs do: [the repository's README](https://github.com/agh-alice/cern-jobs-collector).

| Part | Switch | What it is |
|---|---|---|
| MLClient, the inherited collector | `mlclient.enabled` | hears from MonALISA which jobs run |
| its daily restart | `mlclient.restart.enabled` | a guard against its database writer hanging |
| The new collector | `collector.enabled`, off | takes MLClient's place with `collector.settings.JOB_INFO: "on"` ([how](https://github.com/agh-alice/cern-jobs-collector/blob/main/docs/operations/collector.md#in-mlclients-place)); both may run side by side |
| Job details fetcher | `fetcher.enabled` | asks JAliEn for each job's description, status and trace |
| Certificate watch | `certificateWatch.enabled` | says how long the Grid certificate is valid |

## Before you install it

1. **You ask a production service of CERN.** Use a certificate of your own, of the ALICE virtual organisation, and tell the people who run ALICE's central services. The fetcher starts with 15 requests a second over one connection; go up in steps ([runbook](https://github.com/agh-alice/cern-jobs-collector/blob/main/docs/operations/job-details-fetcher.md)). More than 200 requests a second, more than 120 on average over a day, and more than 8 connections are refused.
2. **A PostgreSQL database**, 16 or newer, and a user who owns it.
3. **A node with 20 GiB of free memory** for MLClient, where it runs.
4. **Two Secrets.** The chart makes none:

```bash
# the database user's password, hexadecimal digits only
openssl rand -hex 32 | tr -d '\n' | kubectl create secret generic database --from-file=password=/dev/stdin
kubectl create secret generic grid-certificate \
  --from-file=usercert.pem --from-file=userkey.pem --from-file=pem-passphrase   # no newline at the end of the passphrase
```

## Install it

```yaml
# my-values.yaml
database:
  host: postgresql.example.org
  name: jobs
  user: collector
  existingSecret: database
certificate:
  existingSecret: grid-certificate
```

```bash
helm install jobs oci://ghcr.io/agh-alice/charts/cern-jobs-collector --version <VERSION> --values my-values.yaml
```

The versions are the [tags](https://github.com/agh-alice/cern-jobs-collector/tags) of the repository; image and chart have the same number.

**As a dependency of a chart of your own:** an exact version, never a range, and the `Chart.lock` in Git ([Helm's documentation](https://helm.sh/docs/topics/registries/)):

```yaml
dependencies:
  - name: cern-jobs-collector
    version: "<VERSION>"
    repository: oci://ghcr.io/agh-alice/charts
```

`Chart.lock` holds the number, not the content. So a version here is never overwritten: `make chart-push` refuses it.

Every setting, with its reason: `helm show values oci://ghcr.io/agh-alice/charts/cern-jobs-collector`, or [`values.yaml`](values.yaml). Why the chart is as it is: [`docs/chart.md`](https://github.com/agh-alice/cern-jobs-collector/blob/main/docs/chart.md).

## What it refuses to render

| | Why |
|---|---|
| MLClient's own loops (`mlclient.detailLoops`) together with a fetcher that asks | both would ask CERN for the same jobs |
| neither of them asking | job details are lost after a day. If CERN wants it so: `fetcher.nobodyAsks` |
| more than 200 requests a second, a mean of more than 120 over a day, or more than 8 connections | CERN has been told of 120 and 8, and we read the 120 as a mean ([decision 8](https://github.com/agh-alice/cern-jobs-collector/blob/main/docs/decisions/0008-the-limit-is-a-mean.md)). The program refuses it, too |
| a mean above the most in a second (`fetcher.meanRequestsPerSecond`) | one of the two is not what was meant |
| a mean above 0 and below 1 | next to nothing of it could be saved up. 0 means: ask nothing |
| the fetcher without a program that writes `job_info` | it takes its work from that table: from MLClient, or from the new collector with `JOB_INFO` on |
| the new collector's `JOB_INFO` on without the fetcher | the fetcher's pod makes the tables that are not there and lets `job_info.site` be NULL |
| a setting it does not know, or a number or switch given as text | Helm reads `"500 "` as 0 and `"false"` as true |

## Moving a running installation to this chart

Give every part the name it has (`mlclient.fullnameOverride` and the others): the name is also the label `app`, by which its Deployment finds its pods, and that cannot be changed. [`ci/production-values.yaml`](ci/production-values.yaml) is an example.

## Monitoring

`monitoring.serviceMonitor.enabled` and `monitoring.prometheusRule.enabled` need the Prometheus operator; `monitoring.labels` are what your Prometheus looks for. `networkPolicy.enabled` lets only Prometheus connect.
