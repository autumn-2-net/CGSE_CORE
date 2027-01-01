# Parallel planning on rotating V2 orders

This follow-up to [the first parallel experiments](parallel-planning.md)
compares the 0.5.6 engine at `942bc02d` with the changes in this round.
One order runs at a time. Parallelism is **within each order**.

## Ownership and service

* The queue samples eligibility once, before workers can mutate cursors.
  When the next ticket belongs to the owner, the owner keeps its turn.
  Otherwise independent peers can run together, even if another waiting
  ticket has a mutable dependency. An unspent part of a visit may move
  to a peer that has not run in this round.
* A worker with a pending handoff signals its peers to yield. Its next
  lease goes to the owner. This is a one-time preference. Actual work
  remains on the shared ledger and the service record follows the ticket.
  The owner drains completed waves before switching strategies or closing
  their storage. A serial proof journal still precludes these waves.
* Regional ordering, private count projections, the allocation prefix
  and its witness check can join balance, quantity, pricing and count
  work. Allocation returns before DFS reads live order conflicts.
  Independent stock views and count searches can overlap. A support
  which joined the same mutable order proof journal stays serialized
  with that count search. A branched integer frontier retains its own
  worker leases. The coordinator only consumes quantity and count
  updates from services that actually ran.
* The balance cursor can replay a fixed stock word on its worker.
  A purchase still goes through the owner's receipt check. Once stock
  delivery is verified, refining coproducts does not need a competing
  search for stock feasibility. An unfunded preview cannot close stock.
* Source changes, transfers, ordering, funding and word pruning can
  execute on distinct payment cursors. Workers stage proposals. Only
  the owner can borrow their replay state, update the payment book,
  register descendants or select and publish an alternative.

## Measurement

The input lists are in [panels](../tests/benchmarks/panels). Each list
contains 24 Expert, 24 H and 24 K orders. We selected by model size and
network tag with a seeded random component. The Java driver received
the ordered inputs, including full catalogs when present. It did not
receive reference answers. Different orders can share a network.

Round 02 used a development panel and an initial holdout. The initial
holdout exposed a delivery delay, so both are now development data.
Round 03 is a fresh confirmation panel opened after freezing the final
policy. Results on this size-biased sample do not estimate the full
corpus success rate.

Each order allowed 400,000 work **per worker** with independent global
compilation and search ledgers, 256 MiB accounted memory and no deadline.
The short deadline control adds 200 ms per order. Printed work includes
rejected debit attempts. Memory is peak order accounting, not process RSS.
Wall times sum driver measurements, excluding corpus decoding and the
external review. Overlap is the sum of active visit durations divided
by wall time, a concurrency indicator that includes waits inside visits.
It is not a hardware CPU utilization measurement. Runs used Java 17,
Serial GC, tier 1 compilation, 1 GiB heap and at most four logical CPUs.

## Results on 216 distinct orders

Each cell compares the baseline with `e49137c9`. The reference data
contains 163 feasible and 53 infeasible labels. A paid preview alone
does not count as either stock delivery or an infeasibility proof.

| Workers | Stock deliveries | Negative proofs | Unresolved | Total seconds | p95 ms | Active overlap | Peak MiB |
|---|---:|---:|---:|---:|---:|---:|---:|
| 1 | 121 / 121 | 52 / 52 | 43 / 43 | 22.69 / 22.56 | 318 / 297 | 0.99 / 0.99 | 40.6 / 40.6 |
| 2 | 128 / 129 | 52 / 52 | 36 / 35 | 37.26 / 22.48 | 636 / 356 | 1.04 / 1.21 | 45.0 / 45.0 |
| 4 | 132 / 131 | 52 / 53 | 32 / 32 | 62.59 / 32.84 | 1259 / 540 | 1.05 / 1.45 | 67.1 / 66.4 |
| 4, 200 ms | 123 / 130 | 47 / 50 | 46 / 36 | 21.34 / 20.11 | 203 / 203 | 1.16 / 1.47 | 48.8 / 54.2 |

At four workers the combined search work fell from 128.51M to 126.00M
and compilation from 5.94M to 5.38M. With the 200 ms deadline, search
rose from 62.72M to 79.14M. Ten more orders reached a conclusion without
losing a previous decision under that deadline. The timing and decision
counts are observations from individual runs with cooperative slices.

For the 129 stock deliveries shared by both four-worker runs, time to the
first verified solution summed to 5.17 s and 3.47 s. For the 121 orders
solved with both one and four workers in the new build, first delivery
fell from 4.29 s to 2.90 s, with 102 faster orders and a median paired
speedup of 1.54x. Four workers solved ten more stock orders than one.
Running all 216 orders still took longer at four workers than at one
because unresolved orders could spend four times the allowance.

On the 72 fresh round 03 orders alone the four-worker comparison went
from 42 to 41 stock solutions with all 19 proofs retained. Elapsed time
fell from 23.53 s to 11.76 s. E013552 finished at 1,595,225 work on
baseline but ran out of work on the new build. With the deadline this
panel went from 40 to 41 deliveries and from 16 to 17 proofs.

All three stock regressions at 1.6M were checked at the normal 60M
per worker. Both builds delivered all three with four workers. The
candidate used 1.90M for E042374, 4.65M for E032468 and 3.26M for
E013552. Keep these as regressions when changing how early parallel
work competes with one promising branch.

## Ablations and limits

On round 02 development, four workers took 19.62 s at baseline,
19.07 s with eligibility filtering, 15.63 s with payment moves and
13.00 s after including region work. All four runs returned 43 stock
solutions and 17 negative proofs. With independent replay and expedited
handoffs, 45 stock solutions were delivered. Disabling counts had also
exposed two of those opportunities. The final version keeps counts
enabled and the full-model validation gate intact.

Running independent stock and count cursors together further lowered
wall time across round 02 from 25.41 s to 21.07 s. The two most recent
four-worker runs took 21.07 and 20.89 s with the same decisions. Compared
with baseline, K031342 and K034653 gained stock solutions, K037454 gained
a negative proof, and E042374 and E032468 became unresolved at 1.6M work.
Both were also unresolved in a repeat. These are real coverage tradeoffs.
K001567, K013267 and K018936 changed purchase materials. Different
materials have no common price here.

The first holdout caught K025333 with an executable word at 8.88 ms and
a final answer at 138.96 ms in an intermediate build. Tracing showed
feasibility work still competing with coproduct refinement. Completing
that handoff directly brought the two times to 9.53 ms and 9.69 ms in
the final version.

A diagnostic panel of K031342, K034653, E008891, E026284, E032468 and
K025333 at 60M per worker returned six stock solutions on both four-worker
builds. Elapsed time fell from 19.33 s to 9.13 s despite search work
rising from 32.99M to 40.26M. On E008891 alone both runs approached
256 MiB. The final run took 7.55 s and 34.63M work versus 14.00 s and
19.45M at baseline. An intermediate version exhausted memory on that
order. Search trajectories remain sensitive to worker timing. On the
43 development orders solved by baseline at 1.6M, both four-worker
builds solved all 43 with the higher allowance, taking 3.21 and 1.85 s.

## Reproduction

Follow the [packed corpus guide](../tests/packed/README.md) to compile
the driver once, then point `$classes` to that driver and each build.
Use a fresh round identifier for each new pair. The sampler excludes
saved repository panels, prior lists in the output directory and any
explicit exclusions. Keep the blind list closed until the strategy
is frozen. A used panel remains useful for regression.

```powershell
python tests/benchmarks/rotate_panels.py build/panels --seed v2-rotate-04
$env:JAVA_TOOL_OPTIONS = "-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xmx1024m"
foreach ($panel in @("02-tune", "02-blind", "03-blind")) {
    $ids = "tests/benchmarks/panels/v2-rotate-$panel.txt"
    foreach ($n in @(1, 2, 4)) {
        python tests/benchmarks/packed_orders.py --cp $classes --workers $n --mib 256 --work 400000 --judge --ids $ids
    }
}
```

Add `--time-ms 200` for the four-worker deadline control. Local timings
used the same binary input stream prepared before starting each JVM.
The packed driver checks the primary plan and alternatives with
`GraphFixtureRegression.review`, checks for retained workspace and
reports unresolved answers separately. Review labels are checked after
the run. A missing reference does not certify a negative answer.

The scoped Java gate had 106 passes and one failure in
`NeighborhoodQuantumTest`. The same failure reproduced at baseline.
The test used a queue turn alone for LP transfers, which yield at the
worker boundary. The revised test supplies a one-unit worker visit during
projection and lifting while keeping the numerical phase and all prior
assertions. The failed case passed on rerun together with related LP,
ownership and parallel tests. The full regression suite was not run.
