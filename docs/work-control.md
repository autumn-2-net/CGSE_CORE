# Explicit work and scheduler service

## Ownership

* Call `PlanningBudget.checkpoint()` to poll cancellation and deadlines. It never spends work. Use it on transitions that could otherwise run without a poll. An ordinary debit already polls.
* Charge model construction with `compilationCharge(units)` and search or independent verification with `charge(units)`. Keep fine-grained scan and arithmetic tick costs where defined. Charge accepted operations at the point of computation. For a bounded atomic pass, admit the cost once before doing it. Never charge a synthetic counting loop on top of the pass.
* Use `Slice.nextUncharged()` to admit a bounded operation. The resumed cursor or its caller owns the computation, once. Checks for completion, queue selection, handing a continuation to a worker, updating a phase and re-reading a finished result do not justify another model or search charge. A failed yield check leaves the cursor and debit untouched.
* API migration removes `PlanningBudget.check()`, `compilationCheck()`, `Slice.next()` and `Slice.nextCompilation()`. Migrate method references according to what the callback actually does. Historical probe originals stay immutable. The maintained replacements and the migration index are the executable versions.

The competitive turn and the worker visit retain their own service clocks. Empty leaf turns consume virtual service. Relay and cache activity can end a worker visit without advancing either request ledger. Do not use these clocks as proof of a mathematical result. See [ledger ownership](anytime-work-ledgers.txt) and [request isolation](request-work-clocks.txt).

## Observability

Read `PlanningBudget.managementMetrics()` after the last worker drains. Live reads are approximate. This accounting works with algorithm tracing off. In a PackedOrders profile, `management.tsv` joins `orders.tsv` by ordinal and ID. Ordinals matter when the same order is repeated.

* Visits count worker activations. Admissions count accepted steps. One root resume can use multiple admissions. Final and waiting transitions end a run of control-only resumes.
* A control resume returns runnable or yields without admitted computation on any linked account. An idle one also recorded zero service. Consecutive control resumes increment the repeat count across visits. Use the longest run, empty leaf turns and the algorithm trace to locate possible spins. A control-only step can still move a cursor, so these are diagnostic signals only.
* Dispatch units and relay counts describe local scheduling activity. Visit metrics belong to the starting account. Tick overruns use the remaining grant after carry. Wall overruns measure elapsed time past the visit deadline at close, including runtime stalls. Both are soft slicing metrics. Neither increases the hard order budget.

## Repetition removed

Integer branch reuse compares the reduced domains in place and retains the row check. This avoids allocating a second set of coordinate arrays for equality. Plan comparison skips the reverse scan once all keys are covered or incomparability is established. A completed summary can be reused without a second traversal. Verification can advance across an empty stage within the same turn. Terminal lot decisions use the balance of their existing grant and recheck fairness between decisions.

## Reproduction

Run `ManagementAccountingTest` with assertions enabled for quota boundaries, catalog completion, cancelled requests, migration and cross-account service. Use the same Java 17 compiler options for both source trees. Feed the same packed binary stream to both builds. The mixed panel concatenates the IDs from `tests/benchmarks/panels/v2-small.txt` and `v2-mixed.txt`, in file order. From the repository root, this script creates a single block. Multiply `ids` by three when writing a cold block followed by two warm blocks in one JVM.

```python
from pathlib import Path
from runpy import run_path

packed = run_path("tests/benchmarks/packed_orders.py")
ids = []
for name in ("small", "mixed"):
    ids.extend(Path(f"tests/benchmarks/panels/v2-{name}.txt").read_text().split())
with Path("orders.bin").open("wb") as stream:
    packed["feed"](stream, packed["BASE"], ids)
```

The optional profile directory must be new. For example, in a shell with a compiled classpath and a prepared input stream:

```sh
java -ea -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=1 -Xmx1024m -cp "$CP" org.cgse.core.PackedOrders 400000 268435456 1 < orders.bin
java -ea -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=1 -Xmx1024m -cp "$CP" org.cgse.core.PackedOrders 400000 268435456 1 true profile < orders.bin
```

Change both processor count and worker count for the four-worker run. Use unprofiled runs for elapsed times. The harness checks delivered plans and verifies that the order releases its tracked memory. A conditional plan alone cannot establish original-stock infeasibility.

## Matched observations

CGSE main `eec7a427` vs `8329b6cf`. The work ceiling applies per ledger and order. All runs used 256 MiB of accounted memory per order, no request deadline and a 4096-unit, 2 ms scheduler slice. Processor affinity was restricted to four logical CPUs. Worker counts refer to the scheduler, with no budget multiplier.

The repeated 400k mixed comparison alternated build order across two fresh processes per build. The table uses per-column medians from four warmed blocks per build after dropping each process's first block. Other panels are single passes on one worker and include warmup. Times sum the driver's per-order measurements. First is the sum of first verified delivery times for the successful orders, so compare it only for matched deliveries. Peak is the largest order's tracked workspace in MiB. It excludes the JVM and does not measure resident memory. The 95th percentile uses sorted zero-based position floor(0.95 * block size).

| Panel and build | SAT/UNSAT/open | Search work | Compile work | Elapsed ms | p95 ms | First ms | Peak |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 82 mixed, 100k base | 40/17/25 | 4,242,310 | 896,369 | 2,435.0 | 77.7 | 554.0 | 26.99 |
| 82 mixed, 100k new | 43/17/22 | 4,178,200 | 840,451 | 2,595.0 | 82.8 | 707.0 | 26.99 |
| 82 mixed, 400k, 1 worker base | 50/20/12 | 11,512,442 | 947,174 | 3,776.5 | 183.7 | 700.5 | 41.30 |
| 82 mixed, 400k, 1 worker new | 50/20/12 | 11,367,359 | 885,434 | 3,983.5 | 190.1 | 734.0 | 46.82 |
| 82 mixed, 400k, 4 workers base | 50/20/12 | 11,512,244 | 960,098 | 3,805.0 | 183.9 | 685.0 | 41.30 |
| 82 mixed, 400k, 4 workers new | 50/20/12 | 11,367,685 | 897,868 | 3,948.5 | 192.1 | 728.0 | 46.82 |
| 96 generated, 100k base | 44/48/4 | 2,204,761 | 89,858 | 1,615.0 | 48.5 | 477.0 | 3.92 |
| 96 generated, 100k new | 44/48/4 | 2,093,546 | 83,538 | 1,602.0 | 44.0 | 453.0 | 3.88 |
| 20 permutations, 400k base | 10/10/0 | 275,312 | 20,247 | 558.0 | 197.4 | 297.0 | 0.90 |
| 20 permutations, 400k new | 10/10/0 | 255,937 | 18,847 | 555.0 | 184.3 | 272.0 | 0.79 |
| 9 difficult, 2M base | 1/5/3 | 14,026,123 | 22,420 | 3,934.0 | 879.8 | 191.0 | 54.03 |
| 9 difficult, 2M new | 1/5/3 | 14,024,200 | 20,919 | 3,489.0 | 874.9 | 179.0 | 52.47 |

The low-budget run gained funded deliveries on E033454, K029649 and E009510. No baseline decision was lost. The mixed 400k runs gained a checked conditional preview on E000300 while its original-stock decision remained open. The generated panel exercises 24 networks with two orderings and two inventory levels. All 48 one-short orders had a shortage proof and a bill. Four funded orders remained open. The permutation panel uses S043003 and S017139 with ten orderings each. These are development samples. No claim is made about the complete corpus or in-game latency.

In the one-worker mixed 400k runs, reported search work fell 1.3% and compilation work fell 6.5%. Warm elapsed time increased 5.5% on one worker and 3.8% on four. Accounted peaks rose by 5.52 MiB. Cold elapsed medians were 4863 to 5023 ms on one worker and 4911.5 to 5168 ms on four. The corrected unit mix and the changed trajectory on capped orders prevent interpreting ledger savings as CPU savings. The figures do not isolate the overhead of instrumentation. The 9-order panel finished 11.3% sooner on one pass. Timing noise and the small sample limit generalization.

A separate diagnostic pass on the mixed block recorded 6,184,451 to 6,005,356 algorithm dispatches overall. Terminal lot dispatches fell from 357,625 to 44,657. Quantity analysis dispatches grew from 206,182 to 285,016. There were 20,433 control-only resumes out of 448,810, with 12 immediately repeated ones. The longest run was 10 on S010009. The pass observed 1,555 service overruns in 9,430 visits. Instrumented wall-clock overruns include the profiler and concurrent host activity. Investigate expensive atomic operations, quantity-analysis dispatch frequency and first-delivery latency before attributing any overall performance gain.

## Validation scope

The production migration inventory covered 1,977 direct calls or references in 343 classes. Production sources and the portable test driver compile against the explicit budget API. The immutable historical probe sources remain available for provenance. The boundary cases include last-item completion in local source ranking and assignment, successor deduplication, trap completion and fractional saturation. Matched decisions were checked against known v2 labels with unknown labels left open. The targeted run covered 152 Java test programs, five maintained probes and 13 Python checks. The offline Gradle assembly and test compilation passed. The full historical suite and the separate GTLCore runtime were outside this run.
