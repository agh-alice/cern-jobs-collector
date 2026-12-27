# Operation

| Runbook | |
|---|---|
| [mlclient.md](mlclient.md) | the inherited collector, the two Secrets, the Grid certificate |
| [job-details-fetcher.md](job-details-fetcher.md) | the fetcher: its limits, how to stop it, how to go up |
| [collector.md](collector.md) | the new collector |

What is only true of our own installation stands at the end of each, under "In datalake-v2".

## Every step is a target

`make` prints the list. They need `kubectl`, bash 4.4 or newer, and the namespace:

```bash
make status NAMESPACE=jobs CONTEXT=my-cluster
```

- **Each says first which cluster it talks to,** and stops if the programs are not there. The kubeconfig of another project in the environment has once been used without a word.
- **Those that change something want the cluster on the command line,** `KUBECONFIG=` or `CONTEXT=`: what is in the environment is not enough. They say what they are going to do, and do it with `CONFIRM=yes`.
- **`status`, `verify` and `certificate` fail if something is not well,** so that a script can ask them. `make` answers every failure with exit code 2.

| Setting | |
|---|---|
| `RELEASE=` | if the chart is installed more than once in the namespace |
| `MLCLIENT=`, `FETCHER=`, `COLLECTOR=` | only for Deployments that were not installed with the chart: their names. Those of the chart are found by its labels, also ours in datalake-v2 |
| `DB_POD=`, `DB_NAMESPACE=`, `DB_CONTAINER=`, `DB_NAME=` | a pod of the database with `psql`. Without them it is asked from MLClient's pod, or without MLClient from the fetcher's: both have a container with `psql` and the login |
| `DB_TIMEOUT=` | how long a question to the database may take, 120s. They only read |
