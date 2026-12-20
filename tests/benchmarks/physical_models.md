# Physical model benchmarks

Use these opt-in probes to search for counterexamples, freeze workloads and
compare two engine builds. They use JDK 17 and Python 3.10+ with the standard
library. Run the commands from the project root. The Windows commands below
use a semicolon in the class path. Use the system separator on other platforms.

## Build the probes

```powershell
$version = (Get-Content -Raw gradle/cgse.properties | ConvertFrom-StringData).version
$jar = "build/libs/cgse-core-$version.jar"
$bench = 'tests/benchmarks'
javac -encoding UTF-8 -cp $jar -d build/physical "$bench/java/PhysicalModelProbe.java" tests/core/java/org/cgse/core/JitMachineSimulation.java "$bench/java/PhysicalExecutionProbe.java"
$cp = "build/physical;$jar"
python -B -m unittest discover -s $bench -p test_physical_models.py
```

Pin identical JVM options, CPU availability and memory limits for paired runs.
The planner probe defaults to one active processor, a 1 GiB JVM heap and a
256 MiB logical planner memory budget. Override them together with e.g.
`--vm "-XX:ActiveProcessorCount=1 -Xmx512m -Dmemory=134217728"`.
Each limit is applied independently to compile and search. A solve uses
the captured FULL domain with previews enabled. `-DnoPreview=true` and
`-Ddiagnostics=true` are useful for diagnosis. Keep diagnostics off when timing.

## Discover and minimize failures

```powershell
python -B "$bench/search_physical.py" --classpath $cp --output build/evolve --distribution circuits --seed 24157701 --size 24 --rounds 3 --depth 3 --shrink 2 --attempts 24 --limits 100000,500000 --warm 12
```

A genome composes physical traces using chains, branches, shared resources,
feedback, alternative inputs, crossed routes and exchange. Leaves include
integer batch mixes and coupled input/output bundles. Replacing a subtree,
splicing two parents, changing scale and perturbing stock generate new problems.
The population includes fresh parents. The `small`, `normal`, `interleaved`,
`varied`, `scaled`, `circuits` and `residue` distributions exercise different
combinations of depth, multiplicity, stock, prices and circulation.

For every generated, mutated, reduced or imported case an independent checker
replays the slot choices against the shuffled rules. A firing pays all inputs
before crediting outputs. For a repeated word the stock at each fixed prefix
is affine in the repetition number, so the first and last turns certify every
intermediate turn. The checker also verifies two nonnegative price vectors.
Even the cheapest option per port must pay at least the value of all outputs.
The funded opening exactly pays for delivery. Withholding one or two raw
materials gives matching lower bounds for raw replenishment. The original
word proves these amounts suffice. An alternative bill containing intermediates
may still be executable.

Only the budget, target count, available stock and scrambled physical recipes
cross the planner's stdin. The Java probe computes prefix requirements from
the original ports and the returned word, checks exact bills and runs the
production verifiers. `sent.tsv` records that input. The private `models.jsonl`
also contains the witness, prices and genome. Keep it away from the solver.
Preserve key order when copying archives.

* `exact` means feasible in the funded case or the certified raw bill in a
  shortage case. `other` means an executable different bill. `false_gap`
  means a funded case returned a shortage. `miss` means no usable answer.
  An invalid plan fails the run. `--collect-errors` can retain all such errors
  during historical replay and still exits with failure.
* Search maximizes the mean of four times the category penalty (0, 1, 2, 3,
  4 for exact, other, miss, false gap, invalid), twice the exhaustion indicator,
  the combined work divided by the limit capped at two, and 0.04 times
  log(1 + elapsed milliseconds), added per measurement. Timing can change the
  population. Replay the archive to reproduce an experiment.
* `hard.jsonl` records the highest scores. Shrinking tests simpler trees, smaller
  counts and deletions of unused options or rules. It preserves the selected
  failure category and any observed exhaustion. For a costly exact solution
  it requires at least 90% of search work and half the original elapsed time.
  See `shrink-*.jsonl` for the decisions and `reduced.jsonl` for the final cases.
  Use `--parents path/to/hard.jsonl` to evolve or shrink a development corpus.
  The full archive includes shrink attempts. Use the same file for both replay
  runs when comparing them.

## Independent comparisons

Generate and hash an independent set before inspecting results. Freeze both
implementations first. Never feed holdout scores into parent selection.

```powershell
python -B "$bench/search_physical.py" --generate --output build/unseen --distribution interleaved --depth 3 --size 32 --seed 64537019
Get-FileHash build/unseen/models.jsonl
$old = "build/physical;path/to/baseline.jar"
python -B "$bench/search_physical.py" --classpath $old --output build/ref --replay build/unseen/models.jsonl --limits 100000,500000 --repeat 3
python -B "$bench/search_physical.py" --classpath $cp --output build/new --replay build/unseen/models.jsonl --limits 100000,500000 --repeat 3
python -B "$bench/compare_physical.py" build/ref build/new --seen build/evolve/models.jsonl
```

Supply a separate compatible probe directory if a baseline has a different
internal ABI. Repeated `--seen` options add more development sets. The optional
novel-topology cohort excludes signatures already seen, using iterative
directed color refinement without item names, recipe order or coefficients.
Equal signatures can conservatively group distinct problems. Report the
unfiltered cohort as well. Test real orders independently.

The comparison checks completion receipts, hashes, actual problems and
measurement multiplicities. Only round measurements enter summaries. Times
in nanoseconds and thread allocations in bytes cover catalog construction,
planning and disposal. They exclude parsing and the external audit. Logical
peak bytes are live planner reservations. Allocation totals measure churn.
The exhaustion flag includes observed stops and counters reaching the limit.
A partial run without a completion receipt cannot stand in for a finished run.

## Execute a fixed witness

Use manageable physical counts here. A billion repetitions may be cheap to
plan and require many virtual ticks to manufacture.

```powershell
python -B "$bench/search_physical.py" --generate --distribution small --size 16 --depth 2 --seed 82731 --output build/machines
python -B "$bench/execution_orders.py" build/machines/models.jsonl build/orders.tsv
java -XX:ActiveProcessorCount=1 -Dbackend=JIT_GRAPH -Dwarm=4 -cp $cp org.cgse.core.PhysicalExecutionProbe build/orders.tsv
java -XX:ActiveProcessorCount=1 -Dbackend=GRAPH -Dwarm=4 -cp $cp org.cgse.core.PhysicalExecutionProbe build/orders.tsv
```

This separate probe gives both executors the same certified word and refunds
for each shared and private machine layout. It checks inventory and reports
virtual makespan, idle slots, probes, dispatches, setup and execution costs.
Use `-DfullTicks=true` to cross-check time skipping, `-Dpump=OFF` to isolate
synchronous execution and `-Dseed=...` for another machine assignment. The
simulation models provider delays and competition. Confirm host behavior
separately on actual orders.
