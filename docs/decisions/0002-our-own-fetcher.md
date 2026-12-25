# 2. Job details by a program of our own

2026-12-23, accepted, in operation since that day.

**Situation.** The collector fetched the details itself, one question at a time over one connection. CERN is 42 ms away, so that is at most 21 questions a second. Fewer than half of the jobs got their details, hours late; after a day a job was given up.

**Considered**

| | |
|---|---|
| several connections by configuration | JAliEn's client library has the switch compiled away |
| several collectors, one for each group of sites | six or more for the load we plan for, and each needs its own database connections |
| many jobs in one question | exists only for the status |
| **a program with several connections of its own** | 21 questions a second for each |

**Decision.** Our own program, with the image's own JAliEn classes, so that its rows are the same to the last character. A limit for all connections together, and a brake that halves the speed when answers get slow or fail.

**Result.** 24 December 2026: of 749,092 jobs last heard of 2 to 26 hours before, 100.00% have their description and 99.90% their trace.
