# Build-supplied test runner: measurements

## One small partition: inside the worker against its own process

Measured before the in-process mode was removed, on commit `7156008ed7`.

| Mode | Median | Fastest | Slowest |
|---|---|---|---|
| `AUTO`, inside the worker's process | 267 ms | 219 ms | 390 ms |
| `ALWAYS`, in its own process | 571 ms | 363 ms | 786 ms |

A separate process adds about 300 ms to a partition.

**What was measured.** The time from handing the partition to the runner until its result, for one partition with one
empty test. Both runners shared one worker process and one file cache. All files were already in the cache, and
nothing was uploaded.

**How.** Three rounds, each in a new worker process: 3 warm-up runs per mode, then 10 measured runs per mode, `AUTO` and
`ALWAYS` in turn. The table is over all 30 measured runs of a mode.

| Median of a round | 1 | 2 | 3 |
|---|---|---|---|
| `AUTO` | 252 ms | 289 ms | 261 ms |
| `ALWAYS` | 466 ms | 659 ms | 572 ms |

**Machine.** Apple M4 Max, 14 cores, 36 GiB memory, Java 25.0.2. Other programs kept the machine busy (load average 26 to 37),
so the rounds differ. Compare later measurements with a round taken under a similar load.

## The runner in its own module with the JSON request file

The same partition in its own process, before and after the change.

| Version | Median | Fastest | Slowest |
|---|---|---|---|
| Before, commit `fbea646fdb` | 361 ms | 332 ms | 575 ms |
| After | 361 ms | 343 ms | 595 ms |

The start time did not change.

**How.** As above, without `AUTO`. Five rounds, before and after in turn, each round in a new worker process: 3 warm-up runs,
then 10 measured runs. The table is over all 50 measured runs of a version.

| Median of a round | 1 | 2 | 3 | 4 | 5 |
|---|---|---|---|---|---|
| Before | 361 ms | 373 ms | 362 ms | 357 ms | 353 ms |
| After | 361 ms | 360 ms | 365 ms | 356 ms | 362 ms |

**Machine.** The same, with a lower load (load average about 9), so these times are not comparable with the table above.

## Downloads when builds bring different runners

What one worker downloaded for three Maven builds, one after the other. The first and third build sent the same runner,
the second another version of it. The worker started with an empty cache.

| Build | Files downloaded | Bytes | Time (median) | Fastest | Slowest | Files already in the cache |
|---|---|---|---|---|---|---|
| First | 18 | 5,030,460 | 196 ms | 190 ms | 199 ms | 2 |
| Second, another runner | 1 | 39,339 | 4 ms | 3 ms | 4 ms | 19 |
| Third, the first runner again | 0 | 0 | 0 ms | 0 ms | 0 ms | 20 |

The first build downloads everything a partition needs: the test classes, their libraries and the runner. Two of its files are
listed twice, on the test classpath and with the runner, so they count as cached. Another runner costs one small download.

**How.** `TwoRunnerVersionsIT`, three runs, each with a new worker and a new cache. The numbers are the partition timing that the
coordinator records. Every build ran the same three small tests.

**Machine.** The same. Worker and coordinator ran on it together, so the times contain no real network. Load average about 12 to 16.
