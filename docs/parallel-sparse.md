# Parallel handoff and sparse quantity analysis

Comparison of CGSE 0.5.6 on main at `ddca4c9f` and `978a45ec`. No host changes.

## Ownership and scheduling

* The planning FIFO can renew a productive private lane before a slower
  sibling drains. Renewal requires a spare worker for each runnable peer,
  independent cursors and an unconstrained parent turn. Competition,
  new evidence, cancellation, a pending handoff or a nonproductive visit
  ends renewal. Evidence or an explicit owner handoff also asks active
  cursors to yield on their next charged poll. An ordinary lane return
  leaves its peers in their current turns. The coordinator still waits for private writes to settle
  before importing results or releasing accounting and memory. Projection
  and mutable conflict sharing stay with their owner.
* The quantity pass can issue an algorithm request for sparse propagation
  while reducing the conservation matrix. An extra worker serves the
  request only after the ordinary peers have lanes. The same sparse
  cursor survives the return to serial execution. The owner collects
  the outcome after both sides drain. The request shares the order ledger.
  Exhausted source work no longer holds independent work in serial mode.
* A restricted LP box could run a quick integer portfolio, decompose the
  box into components and promote its local CDCL trail by the number of
  projected variables. The first learned conflict was enough to keep
  that preference for the rest of the search. Disabling promotion only
  in the immediate repair left the component route open. Branch-wide
  promotion now belongs to the branch portfolio. A nested trail can
  break a service tie on new progress. Trials cannot export a negative
  conclusion about the unmodified domain.

## Exact arithmetic and data flow

* Conservation builds rows from actual ports, using the signed net delta
  once per material. Rows are bucketed by their first nonzero column.
  Natural column order preserves free coordinates. The leading row with
  the fewest live entries wins, with smaller coefficient bit length as
  a tie breaker. The leading entry is eliminated by integer cross products
  divided by the common factor. A singleton pivot fixes one coordinate to
  zero. Scale, merge, gcd, normalization and linking all retain cursors.
* Back substitution follows only incoming pivot dependencies. Deferred
  scale stamps avoid rescanning an entire partial vector on each
  denominator change. A sealed ray holds sorted nonzero columns and
  weights, dropping the index for full support. Cache and validation
  borrow the same immutable representation. Storage grows with live
  coefficients, fill and integer magnitude. The table is released
  before cache capture and original-recipe validation. An interrupted
  or refused basis cannot certify a deficit.
* Congruence and row Hermite reduction share an incidence table for
  exact integer row operations, including sparse derivation weights.
  They retain distinct mathematical rules. No division by a row gcd
  is silently applied to an integer equality. A row operation must
  finish its coefficient, RHS and explanation updates before any
  proof can escape. Divisibility replay uses the participating original
  opposite pairs. Cut derivations are checked against original coordinates.
* Decision diagrams gather signed incidences while projecting the box.
  The suffix minima and maxima advance once per incident coefficient.
  Stamps distinguish a missing coefficient from the previous layer's
  entry. Independent replay reconstructs bounds from the actual axioms.
  Frontier nodes still store their live residual state.
* Message passing limits bitsets, belief workspaces and trial scratch by
  the maximum reachable prefix at each depth. It indexes cached edges
  by rank within the supported domain mask, including bit 31. Numerical
  messages guide search. The integer rows, recipe inputs and physical
  prefixes still determine whether a result is accepted.

## Measurements

The two [round 04 panels](../tests/benchmarks/panels) contain 72 orders
each, with 24 Expert, 24 H and 24 K per panel. The seeded sampler excluded
611 previously used IDs. The main sparse implementation at `ce53ca73` was frozen before the
first run of the second panel. The last worker handoff change was tested
again on both panels. This second comparison reuses the holdout.
These size-biased samples measure this workload only. One order runs at a
time through the scheduler, with 400,000 work per worker, 256 MiB per order,
Java 17, a 1 GiB heap, tier 1 compilation, Serial GC and up to four logical
CPUs. Each cell gives baseline / candidate. The panels include 109 known SAT
and 35 known UNSAT models. A conditional refill does not certify SAT.
A timeout or unknown is never interpreted as UNSAT.

| Workers | Stock delivered | Stock infeasible | Open | Search M | Compile M | Total s | p95 ms | Peak MiB | Active overlap |
|---|---|---|---|---|---|---|---|---|---|
| 1 | 78 / 78 | 30 / 33 | 36 / 33 | 31.55 / 30.60 | 3.60 / 3.50 | 16.86 / 15.18 | 360 / 302 | 37.1 / 35.7 | 0.99 / 0.99 |
| 2 | 83 / 83 | 30 / 35 | 31 / 26 | 50.64 / 48.88 | 4.06 / 3.78 | 17.78 / 13.84 | 494 / 303 | 43.7 / 41.7 | 1.18 / 1.31 |
| 4 | 85 / 85 | 32 / 35 | 27 / 24 | 85.01 / 81.49 | 4.41 / 3.93 | 24.03 / 19.26 | 808 / 510 | 69.8 / 56.6 | 1.35 / 1.77 |
| 4, 200 ms | 84 / 83 | 29 / 35 | 31 / 26 | 51.22 / 51.25 | 3.60 / 3.48 | 13.32 / 13.23 | 203 / 205 | 46.7 / 38.4 | 1.44 / 1.78 |

Times sum in-process order durations. Overlap divides total active visit
time, including any waits inside visits, by elapsed time. Peak is the
largest single order's accounted bytes. Work includes refused attempts.
The main comparison has no deadline and scales work with worker count.
It preserves every prior stock delivery and proof at the same width.
On the second 72 orders alone, four workers kept all 42 stock deliveries,
raised proofs from 20 to 21 and took 10.19 s versus 13.10 s. The first
holdout run at `ce53ca73` gave 42 deliveries and 21 proofs in 10.51 s.

**Tradeoff.** At widths 1, 2 and 4 the sum of first verified times on
common deliveries rose from 3.28 to 3.53 s, 2.34 to 2.71 s and 2.26 to
2.77 s respectively. Across the 78 deliveries shared by the candidate's
one- and four-worker runs, four workers took 2.04 s versus 3.53 s to
first verification, with median paired speedup 1.55x. Harder orders can
consume the larger four-worker allowance, increasing total elapsed time.
The 200 ms control lost E020015 to a timeout. It verified in 226 ms
without a deadline (baseline 134 ms). At 60M per worker on the previous
six cases with coverage changes (K031342, K034653, E008891, E026284, E032468,
K025333), both builds delivered 6/6 on two paired runs. Wall sums
rose from 6.39 / 6.28 s to 7.39 / 8.97 s. Search rose from 27.28 /
27.56M to 28.70 / 32.36M. E032468 went from about 0.34 s to 1.07 s.
E008891 approached 256 MiB in both builds. Parallel timings and trajectories
vary. These targeted comparisons do not give a bound on future latency.

### Handoff experiment

The first four-worker result with the sparse pass took 19.65 s with
2.92 s to first verification summed over the common stock deliveries.
An experimental policy asked every paid cursor to yield whenever any
sibling stopped renewing. In two interleaved runs on the first 72 orders,
wall time fell from 9.12 / 9.12 s to 8.68 / 8.73 s with unchanged coverage.
However, the six-order stress test ranged from 3.17 s with all six to
18.12 s with E008891 open after hitting the memory cap. The failure
does not establish causality in an asynchronous run. We rejected the
broader trigger. A returning lane may simply be waiting to import conflicts.
The retained rule only preempts for a changed snapshot or a request for
the owner. The lease test distinguishes the two events with latches and
checks that the bill stays at nine units.

### Isolated cold conservation

The [scale driver](../tests/benchmarks/java/ConservationScale.java)
asks for two tokens at k1 with just one at k0. Each edge consumes one and
returns one. Both the single ring and the separate pairs conserve tokens.
The control asks for one, deliverable in a single step. Budget 60M work,
16 MiB. Median duration of three fresh passes, excluding recipe setup.

| Columns, shape | Baseline work / candidate | Median ms | Peak bytes |
|---|---|---|---|
| 512 ring | 234818 / 7039 | 14.22 / 1.17 | 2302466 / 203424 |
| 512 pairs | 8680163 / 5509 | 372.88 / 0.69 | 3310290 / 203392 |
| 4096 ring | open / 56319 | open / 9.29 | open / 1622688 |
| 4096 pairs | open / 44037 | open / 5.60 | open / 1622656 |

For 512 columns in pairs the JVM thread allocated 19,770,120 / 562,184
bytes. The peak column is an accounting measure distinct from allocation
or process RSS. The baseline declined the 4096-column reductions within
the memory limit. The new pass certifies both deficits. Every one-token
control stayed open, as expected for this one-sided test.

### Message starvation

On the 144-variable arity-7 case, messages alone took 1,467,724 work.
With all services active, quick CDCL received 45,522,032 work and
messages received 814,215. Suppressing only the immediate repair's
preference still left 40,866,687 work in nested quick CDCL. The combined
wide case had the same failure with 35,144,913 work in quick CDCL.
Both baseline searches exhausted 60M. With the new ownership rule and
sparse paths, the full pipeline used 17,982,136 and 34,633,960 work.
All 16 trials in `CountMessagePipelineTest` passed their original rows
and primitive prefix checks. The independent sum-path comparison made
76,715 checks over 4,854 rows, including packed word boundaries.

### Remaining costs

Elimination can still fill. The new reduction uses one sparse pivot
implementation, with compact full-support rays. A second dense pivot
engine has not been justified by the measurements. Ordered sparse tables
can be slower on densely coupled inputs. The audit also found deliberate
dense storage. The LP paths already choose representations by dimensions
and incidence. Bounded masks and worker-local linear scratch serve other
purposes. Lattice Gram matrices, some packing tables and decision-diagram
frontiers still carry substantial state. The reductions here do not
guarantee constant memory or linear time on arbitrary inputs.

## Validation scope

Gradle 8.8 offline assembly and test compilation passed. The sparse
revision passed 157 targeted Java programs. After the worker handoff
change, 60 related programs passed again, along with `GraphSelectionKeyTest`.
These checks cover cancellation, release order, credit transfer, request
ownership, one-unit slices, arithmetic versus independent references,
fill pressure, proof replay and physical execution. The comparison
includes 8,192 exact row and vector cases. A final built-class replay of
the six prior orders delivered 6/6 in 7.62 s. The scale driver's 48 rows
reproduced the measured verdicts, work and peak bytes. No full regression
or game run was performed.

## Replay

Use the same Java 17 build for both checkouts. For the baseline, copy
the new scale driver and the panel lists into a separate checkout of
`ddca4c9f`. The input order is in the committed lists. Run from the repo
root. In PowerShell, one example for four workers is

```powershell
.\gradlew.bat --offline --no-daemon --max-workers=2 assemble testClasses
$classes = "build/classes/java/main;build/classes/java/test"
javac --release 17 -encoding UTF-8 -cp $classes -d build/sparse-replay tests/benchmarks/java/ConservationScale.java tests/benchmarks/java/PackedOrders.java
$classes = "build/sparse-replay;$classes"
java -XX:ActiveProcessorCount=1 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xmx950m -cp $classes org.cgse.core.ConservationScale
java -ea -XX:ActiveProcessorCount=4 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xmx950m -cp $classes org.cgse.core.CountMessagePipelineTest
$env:JAVA_TOOL_OPTIONS = "-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xmx1024m"
foreach ($panel in "tune","blind") {
    python -B tests/benchmarks/packed_orders.py --cp $classes --workers 4 --mib 256 --work 400000 --judge --ids "tests/benchmarks/panels/v2-rotate-04-$panel.txt"
}
python -B tests/benchmarks/packed_orders.py --cp $classes --workers 4 --mib 256 --work 60000000 --judge K031342 K034653 E008891 E026284 E032468 K025333
```

Use workers 1 and 2 for the other widths. Append `--time-ms 200` to the
four-worker panel command for the deadline control. The Java driver
receives only the ordered original model. It checks returned plans with
the primitive recipe oracle. After Java exits, the Python judge checks
for contradictory outcomes against the reference volume. The panel
results are a targeted comparison, not a complete corpus run.
