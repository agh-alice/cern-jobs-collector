# Runbook: MLClient, the inherited collector

A Java program that listens to MonALISA for every ALICE site and writes one row for each job into `job_info`. It makes its tables itself when it first reaches the database (`mon_jdls`, `job_info`, `trace`; not `mon_jobs_data_v3`, which older versions had). It could also fetch the details of the jobs, one at a time over one connection; the [job details fetcher](job-details-fetcher.md) does that now, and MLClient's own three loops are off (`mlclient.detailLoops`).

**Judge it by the rows, not by its own word.** A dead one has reported "queue 0, 0 ms".

Why its Deployment is as it is: [docs/chart.md](../chart.md).

## 1. What runs

| Object | |
|---|---|
| Deployment, one pod, `Recreate` | containers `client`, the program, and `watch`, which looks every 10 seconds whether rows arrive; before them `schema`, which prepares `mon_jdls` |
| CronJob, with a ServiceAccount and a Role for that one Deployment | restarts it daily at midnight |
| ConfigMaps `...-jdbc` and `...-watch` | defaults of the database driver; the script of `watch` |
| the certificate watch: Deployment, Service, and with monitoring its alerts | section 4 |

What the image expects:

- environment: `PEM_PASSPHRASE`, `SITES`, `APMON_CONFIG`, `POSTGRES_HOST`, `POSTGRES_PORT`, `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_DB`
- `usercert.pem` and `userkey.pem` in `/root/certs`; the command copies them to `/root/.globus`
- the passphrase on standard input

## 2. What it costs others

- **CERN.** It listens, and that costs little. With its own loops on it asks JAliEn about 15 times a second. Tell the people who run ALICE's central services before you start a second installation: every question is then asked twice. One certificate can be used by several at once.
- **The database.** About 530 changes a second, and **up to 43 connections at once** (10 as a rule). Leave room for others beside that. Several of it on one database overloaded it once: never more than one pod.
- **Memory.** It climbs to about the 16 GiB of its Java heap and stays there. If it does not level off below the limit, use `-XX:+ExplicitGCInvokesConcurrent` instead of `-XX:+DisableExplicitGC`. To look at it, in the container `client`: `jstat -gc <pid> 1000 10`; `FGC` must not go up.
- **The network.** It has to reach MonALISA (Jini, ports that change) and, with its loops, JAliEn. The chart does not restrict the way out.
- **The registry.** Its image has a few hundred MB. When a registry refuses anonymous users for a while, as Docker Hub does, the pod shows `ImagePullBackOff`. An image that is named by its digest is not asked for again at later restarts.

## 3. The two Secrets

The chart makes none. Never put a secret on a command line or into Git. If you need files for them, keep them in a directory only you can read, and delete them afterwards.

**The Grid certificate** (`certificate.existingSecret`), three keys: the PEM certificate, the PEM private key (not the `.p12`), and a file with the passphrase and nothing else, no newline at its end (`printf '%s' ... > pem-passphrase`):

```bash
kubectl create secret generic grid-certificate \
  --from-file=usercert.pem=<FILE> --from-file=userkey.pem=<FILE> --from-file=pem-passphrase=<FILE>
```

**The database password** (`database.existingSecret`). Hexadecimal digits only: it goes through `envsubst` into a Java `.properties` file, where `\`, `#`, `!`, `=`, `:` and spaces would corrupt it.

```bash
openssl rand -hex 32 | tr -d '\n' | kubectl create secret generic database --from-file=password=/dev/stdin
```

The driver in the image is PostgreSQL 42.4.0. It speaks SCRAM-SHA-256, but refuses a password stored with fewer than 4,096 rounds, and MLClient then stops without a word.

**After changing either one, restart the programs:** they read them only when they start. The certificate is read by MLClient and the fetcher; the password by these two and the new collector (`make collector-restart`).

```bash
make mlclient-restart NAMESPACE=... CONTEXT=... CONFIRM=yes
make fetcher-restart  NAMESPACE=... CONTEXT=... CONFIRM=yes
```

## 4. The certificate

Nothing renews a Grid certificate by itself.

```bash
make certificate NAMESPACE=... CONTEXT=...     # days left, and whether the programs already use the one in the Secret
make certificate FILE=usercert.pem             # a file, before it goes into the Secret
```

**The alarm.** The certificate watch (`certificateWatch.enabled`) exports how long the certificate is valid. It sees the certificate only, never the key or the passphrase, and has no access to Kubernetes. With `monitoring.prometheusRule.enabled`:

| Alert | Severity | When |
|---|---|---|
| `GridCertificateExpiresInAMonth` | warning | less than 30 days left (`certificateWatch.warnDays`) |
| `GridCertificateExpiresInAWeek` | critical | less than 7 days left (`criticalDays`), or expired |
| `GridCertificateReadErrors` | warning | the watch could not read or parse the certificate in the last hour |
| `GridCertificateNotMonitored` | warning | no word of any certificate for 30 minutes: the watch is down, the Secret or the file is missing |

The last two are there so that silence never means "fine": a missing file gives neither a number nor an error, and only the absence shows it. In Prometheus: `(x509_cert_not_after{job="<the watch>"} - time()) / 86400`.

**Renewing it:**

1. Renew it on the CERN CA portal, for the same name (DN).
2. Put it into the Secret. This looks first whether certificate, key and passphrase belong together, and whether the name is the same as before:
   ```bash
   make certificate-renew NAMESPACE=... CONTEXT=... SECRET=grid-certificate \
     CERTIFICATE=usercert.pem KEY=userkey.pem PASSPHRASE_FILE=pem-passphrase CONFIRM=yes
   ```
   If something else fills the Secret (External Secrets, for instance), it refuses: do the same with the Secret that one reads.
3. The watch notices by itself, within a minute or two, and the alert ends.
4. Restart MLClient, where it runs, and the fetcher, as in section 3. Nothing else restarts the fetcher.
5. `make certificate` again: it says so if one still uses the old one.
6. Tell whoever else uses the same certificate.

## 5. Start and stop it

First the Secrets, then the chart: without them the pod waits (`CreateContainerConfigError`), and `GridCertificateNotMonitored` fires. How to install: the [chart's README](../../charts/cern-jobs-collector/README.md). A healthy start logs that it has found MonALISA and subscribed.

Stopping it is `mlclient.enabled: false`. The fetcher takes its work from `job_info`, so something else has to write that: the new collector with `JOB_INFO` on ([collector.md](collector.md#in-mlclients-place)). Without it the fetcher has to go, too (`fetcher.enabled: false`); the chart refuses anything else. The tables stay. Scaling the Deployment to 0 does not last where something like Argo CD puts it back.

```bash
make mlclient-restart NAMESPACE=... CONTEXT=... CONFIRM=yes     # restart it now
make logs PART=mlclient NAMESPACE=... CONTEXT=... FOLLOW=yes
```

Who may create jobs but not change Deployments can use the right of the daily restart: `kubectl create job --from=cronjob/<its name> restart-now`.

## 6. Is it working, and what if not

```bash
make status NAMESPACE=... CONTEXT=...
```

The newest report has to be seconds old. `job_info` grows first, because MonALISA pushes; `mon_jdls` and `trace` follow as the details are fetched.

| | |
|---|---|
| no rows ten minutes after a start, the pod `Running` | it is up and fails. Its log says why: certificate, passphrase, the way to CERN, the login to the database |
| rows stop | after **one** failed login, or after a failover of the database, it stops writing for good and logs nothing. `watch` sees that no row arrives, and the probe restarts it after a minute. If that does not help, look after the database |
| the database gives no answer | that says nothing about MLClient, so it is left alone for ten minutes, then restarted, and again every quarter of an hour |
| it is restarted again and again | the login is wrong, or the database takes no writes: `make logs PART=mlclient` |

## 7. In datalake-v2

Our installation, for as long as MLClient runs there: `cern-jobs-collector.mlclient.enabled` in its values says whether it does. It runs from this chart, a dependency of `envs/prod/orchestration` in [datalake-v2](https://github.com/agh-alice/datalake-v2). There are its version (`Chart.yaml`), its settings (`cern-jobs-collector` in `values.yaml`) and its Secrets; which repository holds what, for whoever is called at night: [its page](https://github.com/agh-alice/datalake-v2/blob/main/docs/runbooks/mlclient.md).

```bash
make status NAMESPACE=datalake-orchestration CONTEXT=...
```

| Object | Namespace | |
|---|---|---|
| Deployment `mlclient`, CronJob `mlclient-restarter`, Deployment `mlclient-cert-exporter` | `datalake-orchestration` | the image is `groundnuty/mlclient@sha256:6a254de3...`, the build `66ff27d` of 2025-10-29, plus our classes. The original's chart names `0.1.6`, which is not what ran |
| ExternalSecret `mlclient-grid` | `datalake-orchestration` | certificate, key, passphrase, from the Secret of that name in `eso-secret-source-datalake` |
| ExternalSecret `landing-mon-user` | `datalake-orchestration` | the database password, from there, too |
| ExternalSecret `landing-mon-user` | `datalake-storage` | the same, as the `kubernetes.io/basic-auth` Secret that CloudNativePG reads |
| Cluster `landing` | `datalake-storage` | the database `mon_data`, user `mon_user`, at `landing-rw.datalake-storage.svc:5432`. 100 connections at most (`landingDb.maxConnections`) |

`LandingWritesStalled` and `LandingFetchesStalled`, alerts of the storage chart, watch from the database whether reports and details arrive. Trino's catalog `landing` and the nightly ingest read the same tables. Where alerts go depends on the platform's Alertmanager.

When the database gets a new major version, `psql.image` in the values follows it: `watch`, `make status` and `make verify` ask with that `psql`.

### Beside the first generation (V1)

The first generation of the datalake runs the same program on its own cluster, with its own database, and is production. Ours was put beside it on 2026-12-22, "as it is" (the owner), so that both fill from the same sources.

- **The same Grid identity.** V1 uses the same certificate, so a renewed one has to go there, too. It was renewed: valid until 17 January 2028, says the owner (CERN CA 2); `make certificate` shows it.
- **JAliEn was asked twice.** V1 makes about 10 questions a second (its own metrics, 2026-12-22), so about 20 were expected together. ALICE's central services were to be told first, and V1's collector stops when V1 retires.
- **Separate databases.** Ours started empty. V1's history is a matter of its own.
- **Never two on our database:** `Recreate`, and the daily restart, replace one pod by one.
- **The way to CERN** was open from our namespace on 2026-12-22: `aliendb1.cern.ch:6001`, `pcapiserv08.cern.ch:8098` (where V1's was connected) and `alice-jcentral.cern.ch:8098`. Our network policies restrict incoming connections only; the database lets the pod in by its label `app: mlclient`.

### The Secrets there

External Secrets fills them, from the namespace `eso-secret-source-datalake`. So a renewed certificate goes there:

```bash
make certificate-renew NAMESPACE=eso-secret-source-datalake SECRET=mlclient-grid CONTEXT=... \
  CERTIFICATE=usercert.pem KEY=userkey.pem PASSPHRASE_FILE=pem-passphrase CONFIRM=yes
```

They are copied within an hour (`landing-mon-user` into two namespaces: wait for both), or at once with `kubectl -n datalake-orchestration annotate externalsecret mlclient-grid force-sync=$(date +%s) --overwrite`. Then restart both programs.

The certificate was taken from V1's cluster: the Secrets `cern-certificate` (`usercert.pem`, `userkey.pem`) and `pem-passphrase` in its namespace `monalisa-client`. `landing-mon-user` has `username=mon_user` and a password of `openssl rand -hex 32`.

If one is missing there, the ExternalSecret says `SecretSyncedError`, and the pod one step later `CreateContainerConfigError`.

### Switching it on

Two switches belong together: `cern-jobs-collector.mlclient.enabled` in `envs/prod/orchestration/values.yaml` (the program) and `mlclient.enabled` in `envs/prod/storage/values.yaml` (the database's user), changed in one commit, with the test that names the state (`hack/tests/test_mlclient.py`). `make lint` there has to pass; a merge to `main` is live within minutes. `values-mlclient.yaml` is only for tests, and kind keeps it off, because it has no certificate.

1. Both Secrets first. On the database that exists the order does not matter much: until `landing-mon-user` is there, CloudNativePG reports the role under `status.managedRolesStatus.cannotReconcile` and leaves it alone. On a **fresh** one it does: the job that creates it reads the user name from that Secret (`bootstrap.initdb.secret`) and cannot start without it.
2. The commit.
3. Look:

```bash
kubectl -n datalake-storage get externalsecret landing-mon-user      # SecretSynced
kubectl -n datalake-orchestration get externalsecret                 # mlclient-grid, landing-mon-user: SecretSynced
kubectl -n datalake-storage get cluster landing -o jsonpath='{.status.managedRolesStatus}{"\n"}'   # mon_user under "reconciled"
make status NAMESPACE=datalake-orchestration CONTEXT=...
```

### The database's user

**`mon_user` is the owner that CloudNativePG creates at the start**, with a random password in the Secret `landing-app`. Switching MLClient on puts it under `spec.managed.roles`, with the password from `landing-mon-user`. Read in the documentation and source of CloudNativePG 1.30:

- The role is accepted: refused are only `postgres`, `streaming_replica`, `cnpg_*` and `pg_*`. CloudNativePG's own example manages `app`. Before that, the live status listed `mon_user` as `not-managed`.
- It compares the role's attributes with what is declared, and takes the default of `CREATE ROLE` for whatever is missing. So `login: true` has to be there, or the owner could not log in any more. `inherit: true` and `connectionLimit: -1` are the defaults, written out so that the object does not differ from the live one.
- The ownership does not move: it only does `ALTER ROLE` and `COMMENT ON ROLE`.

**Two things in CloudNativePG write that password.** The second is the instance manager: after each of its starts and each failover it sets the password from the application Secret, `landing-app` unless told otherwise. With the managed role alone every restart would bring the old password back, until the role is reconciled again; nobody knows how long that takes. So the cluster also has `bootstrap.initdb.secret: landing-mon-user`, and both write the same. That setting still counts after the start: `GetApplicationSecretName()` reads it at any time, and neither the webhook nor the CRD forbids changing `bootstrap`. This is from the source; it had not been tried on a live cluster when it was written. If it misbehaves, removing the `secret:` lines in `templates/landing-db.yaml` leaves the managed role, with that window.

What follows from it:

- **`landing-app` is stale for `mon_user`.** CloudNativePG makes it no more, and the one that exists keeps the old password. Whatever builds a connection from it (the recipes for `PG_URL` in datalake-v2's `ingestion-pipeline.md` and `bootstrap-cyfronet.md`) has to use `landing-mon-user`. The Secret `ingest-env` has the password inside `PG_URL`: change both together, or the nightly cannot log in.
- A manual `ALTER ROLE mon_user NOLOGIN` is undone.
- Whoever uses the old password can no longer log in from the moment it changes.

### Switching it off

Set `cern-jobs-collector.mlclient.enabled: false`, and either the new collector's `JOB_INFO` to `"on"` or the fetcher off, in `envs/prod/orchestration/values.yaml` **only**. Switched off in the storage chart as well, the user's password goes back to that of `landing-app`: at once or at the next restart of the instance manager, depending on what that remembers. Do not rely on either; if anything still uses the password of `landing-mon-user`, change that first.

What is switched off is removed, the two Secrets with it (`creationPolicy: Owner`). The tables stay.
