# 8. The fetcher's limit is a mean over a day, with room for peaks

2026-12-25, accepted.

**Situation.** The fetcher had one limit, 120 requests a second, the most CERN has been told of. Measured since 2018, the busiest hour needs 88 requests a second, 106 with the 20% of headroom that is wanted, and the program really makes 114 (120 less its own margin of 5%). It fits, but only just, and after an outage it catches up slowly. The owner of the project, on that day: the limit is one on average; in peak hours 200 is fine. At more than 100 requests a second CERN answers in 48 ms on average (46 to 49, fifteen spans of ten minutes), so the 8 connections, which stay, reach some 165 a second.

**Considered**

| | |
|---|---|
| a higher limit and nothing else | the mean is then whatever the jobs need, and nothing holds it |
| a window of 24 hours that slides | once it is used up it stands still for hours |
| **a token bucket** | the usual way: [golang.org/x/time/rate](https://pkg.go.dev/golang.org/x/time/rate) ("a token bucket of size b, initially full and refilled at rate r tokens per second"), [Bucket4j](https://github.com/bucket4j/bucket4j) (capacity and refill), [Guava's RateLimiter](https://github.com/google/guava/blob/master/guava/src/com/google/common/util/concurrent/SmoothRateLimiter.java) (what has come in is counted from the time passed, when it is asked, and capped). Once it is empty it goes on, at the speed it is filled with |
| a library for it | the image has none, none of the three keeps what is left in a file over a crash, and it is some 60 lines (`src/Allowance.java`) |

**Decision.** Two numbers: the most in a second (`fetcher.maxRequestsPerSecond`, up to 200) and the mean over a day (`fetcher.meanRequestsPerSecond`, up to 120, which is also what it is when unset). Where the first is above the second, a bucket holds `B` requests and is filled with `r` a second, so that in any 24 hours at most `r × 86,400 + B` leave, and that is `mean × 86,400`:

- `B` is six hours of the difference, `(most − mean) × 21,600`, but no more than four hours of the mean, so that `r` is never below 5/6 of it.
- With 200 and 120: `B` = 1,728,000 and `r` = 100 a second.
- It only ever holds a request back. The lease, the stop file and the pacing that lets no burst out stay as they are. The brake slows down to half of what it really asks, so with the bucket empty to half of `r`, and the speed it starts with and the slowest one are shares of what the two limits leave (a quarter and 1/64): as shares of the most they would mean nothing where the mean is small.
- What is left is in a file in the pod, written once a minute, less the most that can go out in that minute, so that a crash gives nothing back.
- One clock, which nobody sets: the time since the machine started (`/proc/uptime`, "including time spent in suspend", [proc_uptime(5)](https://man7.org/linux/man-pages/man5/proc_uptime.5.html)), for counting and for the file. The directory is in memory, so the file never outlasts that start.
- Only no file means full. One that cannot be trusted means nothing saved up, and while it cannot be written nothing is asked and the program shows no sign of life, so that it is started again. (The first version went by the wall clock and took an unreadable file for a full bucket; a review on the same day changed both.)

**Consequences**

- **What it can ask for ever is `r`, not the mean.** A need that stays above 100 a second empties the bucket and falls behind from then on: at 106 in 3.3 days, at 114, which the limit of 120 covered, in 1.4. It is accepted: the busiest day since 2018 needs 51, the busiest hour 88. If the need of whole days comes near 100, this has to be looked at again: a smaller `B` gives a higher `r`.
- A peak at 200, which the program makes at 190 a second, empties a full bucket in 5.3 hours; with 8 connections, at some 165, in 7.4 hours. Nothing but idle time fills it: from empty, 4.8 hours without a request.
- **A new pod begins with a full bucket**: a release, a change of values, `make fetcher-restart`, a drained or restarted node. Each can add up to `B` to that day, 20 a second on average. It was accepted because a new pod is rare. To keep it in the database would avoid that, at the price of a table of its own.
- A crash costs up to a minute of the most, 12,000 requests at 200.
- CERN has been told of 120 a second. That it is a mean, and the peaks of 200, is our reading; to tell them is the owner's to do.
