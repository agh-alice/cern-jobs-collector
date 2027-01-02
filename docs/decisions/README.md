# Decisions

Why things are as they are, one page each, in the form of [architecture decision records](https://adr.github.io/). A decision is not edited when it is overtaken: a new one replaces it and says so.

| | | Status |
|---|---|---|
| [1](0001-one-repository-for-both.md) | One repository for both programs, with their chart | accepted |
| [2](0002-our-own-fetcher.md) | Job details by a program of our own | accepted, in operation |
| [3](0003-cern-libraries-from-source.md) | CERN's libraries: current, and built from their source | proposed |
| [4](0004-replace-the-inherited-collector.md) | Replace the inherited collector | accepted, on trial |
| [5](0005-license-gpl-3.md) | License: GPL-3.0 | accepted |
| [6](0006-job-numbers-from-the-status-stream.md) | The source of job numbers is the status stream | accepted, on trial |
| [7](0007-cerns-counts-of-jobs.md) | CERN's counts of jobs by site are kept as they come | accepted |
| [8](0008-the-limit-is-a-mean.md) | The fetcher's limit is a mean over a day, with room for peaks | accepted |
| [9](0009-read-a-trace-again.md) | A job that reports again has its trace read again | accepted |
| [10](0010-the-new-collector-writes-job-info.md) | The new collector writes job_info | accepted |
| [11](0011-the-course-of-cpu-memory-and-disk.md) | The course of a job's CPU, memory and disk comes from its trace | accepted |
| [12](0012-what-cerns-queue-says-of-a-job.md) | What CERN's queue says of a job is kept with its status | accepted |
| [13](0013-the-text-of-the-traces.md) | The text of each job's trace is kept, masked and packed | accepted, not live yet |
| [14](0014-paths-by-opentelemetry.md) | The way of a question is told as a path, by OpenTelemetry's SDK | accepted, not live yet |
| [15](0015-classes-from-the-image.md) | Every class the collector runs is in its image | accepted |
| [16](0016-what-a-job-has-spent.md) | What a job has spent is read by us, without three faults of the inherited parser | accepted |
