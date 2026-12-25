# 1. One repository for both programs, with their chart

2026-12-25, accepted.

**Situation.** The collector's source was in a repository of its own, its deployment in datalake-v2, and the fetcher in datalake-v2 as well. The image in operation was built by hand from a copy that is in no commit.

**Decision.** Source, tests, image, chart and documents of both programs live here. datalake-v2 only says which version runs, with which settings.

**Why together.** They write the same table, the fetcher's work is what the collector has written, and they use the same CERN libraries and certificate. A change of one is regularly a change of the other.

**Consequences.** Whoever wants to collect ALICE's job data can use this without the rest of the datalake. The chart must not know anything about datalake-v2: names, namespace, database and Secrets are settings.
