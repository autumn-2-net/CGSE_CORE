# Out-of-order work on one planning request

These measurements compare CGSE 0.5.6 at `a3444572` with `d33cea6d` on main.
The API, version and GTLCore installation are unchanged.
See [the subsequent rotating-panel comparison](parallel-rotation.md)
for partial parallel admission, payment cursors and worker-side replay.

## Cooperation and ownership

The old graph dispatcher usually ran one strategy at a time until an
integer frontier split. Even four available workers averaged about one
active worker across the large panels. Starting integer work as soon as
quantity elimination began could also interrupt a productive balance trial
long before there was a useful conflict to exchange.

* The dispatcher now consults progress of the live balance and ordering
  cursors during elimination. Heavy analysis can still start the counts
  cursor. This change also applies with one worker.
* With multiple workers, the ordinary queue may lease independent source
  balance, quantity, terminal pricing and single-lane count work together.
  The dispatcher checks the whole ready set before lending workers. A
  branching count frontier uses its existing tree scheduler. Serial
  recording of a proof journal and mutable assembly stay with the owner.
* A visit can move to an unserved sibling as soon as its first cursor
  yields. Each ticket can run once in that round. The transfer uses the
  remainder of the **same** service grant, including dispatch overhead.
  Dispatch affects fairness and telemetry without debiting search work.
  Actual work and memory are still charged against the shared order.
* A wave follows the immutable result channel for that order. Publication
  can be observed before the other workers finish. A separate one-way
  handoff can ask the owner to inspect private state, without asserting a
  result. At a cursor boundary an integer worker can refresh its immutable
  conflict snapshot after a sibling transfer. Mutable frontier ownership,
  proof accounting and workspace release still require a drain.
* An in-progress physical replay keeps its original visit when another
  worker publishes. Preempting it could postpone its comparison past the
  last unit of service. Cancellation, slice and hard limits still apply.
  The test forces each verifier to fall behind the other in turn.
* At interrupted receipt joins an equal-cost ACYCLIC proposal cannot
  displace the retained execution. An original-stock proof can be exposed
  on other receipts in the same full request. Restricted conclusions stay
  restricted. No optimality bound is copied to a different receipt.

The worker count changes the total work allowed in the benchmark. It
does not grant each strategy a separate order or guarantee linear speedup.
The serial dispatcher still selects one cursor. Parallel completion order
can change, and an unverified candidate cannot close a sibling's domain.

## Experiment

Each 72-order panel contains 24 each from Expert, H and K. Selection
excluded IDs found in previous local ID lists and repository panels,
documentation and tests. It sampled 160 per group using a fixed seed,
preferred the largest 14 eligible networks and mixed in smaller networks,
with a per-network-tag cap of six within each panel. Recipe counts range
from 3,714 to 5,903 for E, 122 to 651 for H and 113 to 280 for K. The
two fixed ID lists are disjoint. Underlying networks may recur. The
holdout was opened after choosing the initial dispatch policy and reused
for integration checks, so future tuning should use a new holdout.

The planner received the complete original input in registered order.
The Java driver replays results and alternatives on the physical input
and checks for retained budget bytes. The Python judge reads reference
labels separately after solving. UNKNOWN on either side cannot establish
a contradiction. UNSAT here means an original-stock proof, including
requests with a conditional refill available.

The comparison used Java 17, assertions, Serial GC, tier 1, a 1 GiB JVM,
four logical CPUs available, a 256 MiB order cap and the public scheduler
with a 4,096-unit / 2 ms slice. Per-order elapsed time ends after planner
cleanup and excludes external replay. Peak means the largest per-order
accounted allocation in MiB, not process RSS. The p95 uses sorted index
`floor(0.95 * n)` from zero. Each large row is one pass of both lists in
separate JVMs, including cold starts. Timings and deadline outcomes vary.

## Observations

The primary run gives each order 400,000 work per worker with no
deadline. Work below sums the reported search counters in millions.
The counters include refused debits. The accepted prefix remains capped.
"First" sums time to a verified plan on SAT rows only, so compare it
directly only across identical solved sets.

| Code | Workers | SAT | UNSAT | Open | Search M | Compile M | Total s | p95 ms | First s | Peak MiB |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Baseline | 1 | 70 | 36 | 38 | 35.98 | 3.45 | 17.77 | 327 | 4.12 | 47.29 |
| Current | 1 | 78 | 36 | 30 | 30.82 | 3.45 | 15.09 | 290 | 3.02 | 49.24 |
| Current | 2 | 82 | 37 | 25 | 50.72 | 3.80 | 21.94 | 633 | 2.83 | 53.06 |
| Baseline | 4 | 86 | 37 | 21 | 91.23 | 4.05 | 44.12 | 1197 | 10.82 | 60.87 |
| Current | 4 | 86 | 37 | 21 | 83.30 | 4.12 | 33.74 | 1108 | 5.49 | 57.65 |

* At four workers, all 144 decisions and reported bills matched between
  versions. Of 86 deliveries, 81 had an earlier first witness. On the
  holdout alone, time fell from 20.97 to 15.88 seconds at 43 SAT and 22
  proofs. The single-worker gain on the two panels was five and three
  additional SAT respectively, with no proof losses.
* Across the 78 orders solved by both worker counts on current code,
  four workers reduced total elapsed from 3.081 to 2.310 seconds and
  time to first witness from 3.017 to 2.243 seconds. At four workers the
  37 proof orders still took 17.34 seconds and the 21 open ones took
  10.83 seconds. More search headroom can increase total elapsed.
  Worker active time divided by elapsed was only 1.09, up from 0.99.
  This measures overlap including waits, not CPU utilization.
* As a diagnostic, sharing only 400,000 total across four workers gave
  78 SAT and 35 proofs in 13.44 seconds. K005382 remained open instead
  of proved. The scaled run proved it. Fixed work is a sensitivity check.
* Before adding out-of-order notifications and visit transfers, the
  co-scheduled build already reached 86 SAT and 37 proofs at four workers,
  with 83.29M search work and 38.24 seconds in one pass. The final build
  used similar work. Separate runs vary, so the full improvement cannot
  be attributed to the handoff mechanism alone.

### Matched 200 ms per-order deadline

The same scaled work limits apply in addition to the deadline. This
measures coverage under time pressure. It does not set a production
timeout. The clock is cooperative.

| Code | Workers | SAT | UNSAT | Open | Search M | Elapsed s | Peak MiB |
|---|---:|---:|---:|---:|---:|---:|---:|
| Baseline | 1 | 66 | 32 | 46 | 31.52 | 16.22 | 47.06 |
| Current | 1 | 76 | 34 | 34 | 27.01 | 13.40 | 49.24 |
| Baseline | 4 | 73 | 32 | 39 | 40.12 | 17.93 | 51.51 |
| Current | 4 | 80 | 35 | 29 | 44.89 | 14.02 | 54.88 |

### Other checks

* For latency, select the 36 SAT rows in baseline single-worker
  development order. Repeat the list three times with 60M per worker,
  discarding the first pass. Elapsed across the remaining 72 requests
  was 1.471 / 1.109 / 1.058 seconds with 1 / 2 / 4 workers, compared
  with 3.065 / 2.861 seconds on the old 1 / 4 worker configurations.
  Four workers gave 1.39x relative to the current serial run. The last
  doubling gave only 1.05x. The orders were selected for known success,
  so this check says nothing about coverage.
* A local load harness used the same 108 requests with a FIFO window
  of four outstanding clients on one scheduler. Whole-process time
  including startup, decode, replay and output was 3.436 / 1.804 seconds
  with 1 / 4 workers. Baseline at four was 3.450 seconds. This is a
  throughput observation under concurrent load, separate from latency.
* On the 82 earlier small and mixed orders, four workers at 400k each
  moved from 54 SAT / 21 proofs to 55 / 21 (E050000 gained). Elapsed
  fell from 11.82 to 9.89 seconds, but p95 rose from 710 to 729 ms and
  peak accounting from 60.99 to 70.35 MiB.
* On 24 previously constructed networks with two permutations and two
  stock levels, 100k per worker at four workers gave 44 SAT / 48 proofs /
  4 open on both versions. Four of the 48 shortage previews still asked
  for more than the known one-unit repair. A proof that stock is
  insufficient does not prove that the quoted bill is optimal.
* The 418 / 419 raw-stock regression includes recycling and both recipe
  orders. The reversed cycle still needs about 140k work to recover the
  one-unit bill versus about 3k on the direct order without recycling.
  The original tight 5k gate remains on the simple case.

## Reproduction

Build the test driver as described in [the packed corpus guide](../tests/packed/README.md).
Use the same driver and panel IDs for both revisions, compiling each
revision's main sources separately. For each panel use the following
PowerShell commands, with `$classes` pointing to that build.

```powershell
$env:JAVA_TOOL_OPTIONS = "-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xmx1024m"
foreach ($panel in @("dev", "holdout")) {
    $ids = "tests/benchmarks/panels/v2-large-$panel.txt"
    foreach ($n in @(1, 2, 4)) {
        python tests/benchmarks/packed_orders.py --cp $classes --workers $n --mib 256 --work 400000 --judge --ids $ids
    }
}
```

Add `--time-ms 200` for the deadline comparison or `--fixed-work` for
the equal-total-work control. The local measurements fed pre-encoded
orders in the same format to avoid stdin stalls. No reference plan
was included in the input. Run `AnytimeParallelLeaseTest`,
`CountAnytimeParallelTest`, `CountWaveRelayTest` and
`GraphSupplyAdmissionTest` with assertions enabled to exercise the
handoff, proof, replay, release and budget boundaries.
