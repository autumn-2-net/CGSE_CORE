# CGSE 0.6.0 solver checks

Engine baseline `0ecbbc33` (same main sources as `978a45ec`), candidate
`cfbeadcd`, API and clean build `0c96815c`. This isolates the last solver
changes on main. It does not measure the whole delta from the older shipping
0.5.6 engine. The status API change in `c6148b84` requires the 0.6 line.
See [host migration](planning-status.md) before using with GTLCore.

## Changes and checks

* The conservation goal and the price bound now read the exact terminal
  reserve, as they already did for initial inventory. A reversible A/B
  pair with a reserve of 2^90 A and an order for one B distinguishes a
  zero surplus from a one-unit surplus even though both long views saturate.
  The old resource test missed the zero-surplus obstruction. The new test
  alternates requests through the same compiler.
* Sparse elimination drops the cancelling lead immediately. Let U contain
  the updated entries on a pivot's support and V the other entries before
  multiplying by m. For a = gcd(gcd(U), m), the row content equals
  a ? gcd(U/a, V), since gcd(U/a) and m/a are coprime. Empty support
  contributes zero to a gcd. Divide V by the residual factor before applying
  m/a. A stored unit certifies that the residual factor is one, even when
  a exceeds one. The natural column order and exact dense oracle stay fixed.
  96 new signed and wide cases exercise interrupted normalization. The
  8,192 existing row and vector comparisons still run.
* CountLcg tracks complete original rows satisfied at the current lower
  endpoints. A bound increase invalidates positive incidences before row
  pooling. Backtracking clears the cache incrementally. Skips respect the
  end of the current circular scan. Cuts, imported clauses, rounding and
  external proposals are checked separately. The activity-only selector
  can stop at the previous maximum until a backtrack. Fixed prefixes shrink
  on undo. Neither shortcut supplies a proof. The finite suite replays
  certificates against 256 enumerated models and tests 1,320 arithmetic
  boundaries. On 256 independent pairs with x+y=1, the isolated check
  fell from 184,193 to 37,790 work with row reuse and to 5,277 including
  selection reuse. All three took 1,280 unfinished visits. These are
  search-only measurements before the regression's extra invalid proposal.
* Sorting material columns by incidence was rejected. A small stress
  panel gained one answer but a six-order control lost one at 1.6M work
  per worker. At 60M per worker the same trial was interrupted during
  E008891 after only two completed orders. That partial run is excluded.
  A fused scaling trial kept large products and took 13.74 s on the 36
  selected stress orders. Deferred content with checked word arithmetic
  took 11.85 s against 12.68 s on the baseline. All timing comparisons
  here are individual observations and subject to scheduling noise.

## Fresh order panels

Two disjoint panels of 600 orders, each with 200 Expert, 200 H and 200 K.
The seeded draw excluded previous IDs, used inputs alone, sampled 1,360
per family and limited a tagged network to 50 appearances per panel.
The development set contains 455 known feasible and 145 infeasible orders.
The holdout contains 454 feasible and 146 infeasible orders. Holdout
results were compared only after freezing the candidate. PackedOrders
checks delivery against primitive recipes and inventory. The separate
judge reads the reference volume after solving. A preview alone cannot
count as a delivery or a proof.

Baseline / candidate. Search and compilation in millions of charged work.
Time is the sum of in-process order durations, p95 is per order, peak
is the largest accounted planning reservation in MiB. First is the number
of first-verified timestamps and their median latency in milliseconds.
Only four logical CPUs were available. Four workers share 1.6M work,
one worker gets 400k. Both have 256 MiB and no deadline.

| Panel | Workers | Delivered | Proven infeasible | Open | Search M | Compile M | Total s | p95 ms | Peak MiB | First count | First ms |
|---|---|---|---|---|---|---|---|---|---|---|---|
| dev | 1 | 325 / 325 | 140 / 140 | 135 / 135 | 131.188 / 131.193 | 13.758 / 13.759 | 52.928 / 51.548 | 261.69 / 256.94 | 56.988 / 56.959 | 325 / 325 | 20.77 / 19.96 |
| dev | 4 | 384 / 385 | 145 / 145 | 71 / 70 | 329.656 / 329.683 | 14.908 / 14.853 | 72.597 / 68.892 | 470.35 / 433.98 | 208.259 / 208.869 | 384 / 385 | 16.39 / 15.8 |
| blind | 1 | 330 / 330 | 141 / 141 | 129 / 129 | 128.392 / 128.411 | 13.802 / 13.804 | 56.174 / 52.917 | 284.24 / 266.5 | 42.856 / 42.826 | 330 / 330 | 20.66 / 19.51 |
| blind | 4 | 367 / 367 | 146 / 146 | 87 / 87 | 331.245 / 332.431 | 15.26 / 15.188 | 73.054 / 69.237 | 442.23 / 419.16 | 69.327 / 72.573 | 367 / 367 | 13.5 / 12.99 |

Single worker decisions matched on all 1,200. With four workers, E038956
and K026410 moved from open to delivered, E026938 moved in the other
direction. Across both panels the solver delivered 752/909 known feasible
orders vs 751/909. It proved 291/291 infeasible orders in both builds.
Search work went up 0.18%, measured time fell 5.2% and p95 fell from
457.46 to 432.66 ms. The median first verification fell from 15.49 to
14.63 ms. Four workers delivered 97 more orders than one at four times
the work allowance. The cumulative elapsed time was higher. This does
not establish a general parallel speedup.

The six older 60M-per-worker controls delivered 6/6 in both builds.
Elapsed time fell from 7.43 to 2.96 s, chiefly because E008891 happened
to take 2.89M work instead of 20.25M. At 1.6M per worker, E008891
alternated between open and delivered on the candidate. Treat this
as a long-tail risk.

On six additional three-order runs per version, alternating baseline and
candidate process order, K026410 delivered 0/6 then 6/6. E038956 and
E026938 stayed open 6/6 on both builds. The full-panel loss on E026938
is recorded, though isolated reruns did not identify a consistent
regression. With 60M per worker all three delivered on the candidate,
using 2,070,427 / 879,974 / 1,678,179 search work respectively in
E038956, K026410, E026938 order. The older 72-order round 04 holdout
with a 200 ms deadline moved from 41 to 42 deliveries, retaining 21
proofs. E020015 changed to delivered in that run.

## Verification and limitations

The release build passed binary surface checks (2,092 entries), portable
source boundaries and artifact verification. Among 98 selected Java
entry points, 97 initially passed, including 16 message pipeline trials.
RequestRoundTripTest still expected FUNDED for a 3-of-7 partial delivery.
The baseline returned PARTIAL too. The updated check passed all eight
modes against the release jar and now requires both the right amount and
proof scope. A restricted model cannot export a global negative proof.

The six historical pricing crashes all completed the independent pricing
check without exclusion. With 8M work, synchronous planning delivered
E028950, E013123 and E039392. E016858, E000829 and E015741 remained open.
No full regression, GTLCore upgrade or game test was run. The 0.6 jar
cannot be combined with a host requiring 0.5.

## Reproduction

Use Java 17 and the same four-CPU affinity on each checkout. The baseline
needs the new panel text files, copied in the committed order. Solve
one order at a time with the scheduler. The comparison used the same
tier-1 JVM settings, with predecoded input streams and no algorithm tracing.
The input stream carries original recipes and stock only. Wall measurements
exclude JVM launch, binary decoding outside Java and offline judging.

```powershell
.\gradlew.bat --offline --no-daemon --max-workers=2 assemble testClasses
$classes = "build/classes/java/main;build/classes/java/test"
javac --release 17 -encoding UTF-8 -cp $classes -d build/sparse-replay tests/benchmarks/java/PackedOrders.java
$classes = "build/sparse-replay;$classes"
$env:JAVA_TOOL_OPTIONS = "-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xmx1024m"
foreach ($workers in 1,4) {
    foreach ($panel in "tune","blind") {
        python -B tests/benchmarks/packed_orders.py --cp $classes --workers $workers --mib 256 --work 400000 --judge --ids "tests/benchmarks/panels/v2-rotate-05-$panel.txt"
    }
}
python -B tests/benchmarks/packed_orders.py --cp $classes --workers 4 --mib 256 --work 60000000 --judge K031342 K034653 E008891 E026284 E032468 K025333
python -B tests/benchmarks/packed_orders.py --cp $classes --workers 4 --mib 256 --work 400000 --judge E038956 K026410 E026938
python -B tests/benchmarks/packed_orders.py --cp $classes --workers 0 --mib 256 --work 8000000 --check-pricing --judge --ids tests/benchmarks/panels/v2-pricing.txt
foreach ($case in "ConservationArithmeticTest","CountLcgFiniteTest","RequestRoundTripTest","CountMessagePipelineTest") {
    java -ea -XX:ActiveProcessorCount=4 -cp $classes "org.cgse.core.$case"
}
```
