# Indexed CGSE corpus volumes

The normal test drivers read these volumes directly. They require only Python's
standard library. The Java planner and the production JAR have no corpus dependency.

| File | Members | Original contents |
| --- | ---: | --- |
| `cases.cgpk` | 20,927 cases and their manifest | 20,653 graphs and 274 count models in original order |
| `captures.cgpk` | 543 | 578 source paths in `../datasets/index.json`, including binary encodings and original whitespace |
| `oracles.cgpk` | 2,205 | Immutable inputs and certificates listed in `../oracles/provenance.json` |

Run from the repository root. Export creates a **new** directory and never
overwrites an existing tree. Add `--volume cases`, `--volume captures` or
`--volume oracles` to operate on only one volume.

```text
python tests/test_cgpack.py
python tests/pack_corpus.py verify
python tests/pack_corpus.py export --dest build/original-tests
python tests/pack_corpus.py build --base build/original-tests --packed build/repacked
python tests/pack_corpus.py verify --packed build/repacked
```

The builder verifies all indexed members. Export of the historical gzip
wrappers uses level 9, no filename and zero mtime, and checks the historical
compressed digest. A different zlib version can change those bytes. Native
reads and integrity checks use the original decoded content directly.
When updating a dataset, stage the loose files and their index together and
review the fingerprints before replacing the tracked volume. Keep the build
directory outside `tests`. Tests reject loose copies shadowing a packed corpus.
Private player material belongs in the local evidence store.

## CGPK version 1

* A little-endian header `<8sII32s` carries the magic
  `43 47 50 4b 01 0d 0a 1a`, decoded block size, packed directory size and
  SHA-256 of the little-endian block size followed by the packed directory.
* Each data block is one independent XZ stream with LZMA2 compression and
  CRC64. Only the last decoded block can be short. The reader keeps one
  decoded block per open volume and streams members spanning many blocks.
* The final XZ stream contains the number of blocks, their packed lengths,
  the number of members, then UTF-8 name length, name bytes and decoded length
  for each member. Unsigned fields use canonical unsigned LEB128. Prefix sums
  locate the relevant blocks without decompressing earlier members.
* Logical member names cannot contain absolute paths or parent traversal.
  No Python pickle, external archiver, game installation or native solver
  is needed. Directory, integer and decode lengths are bounded on input.

The cases index stores binary identifiers, source metadata, labels and counts.
Each ordinal identifies a record with its own label and ordered origins.
Ordinary graph records store UTF-8 material names once per model, followed by
numeric references, quantities and recipes in their original order. Slot
and integer models use compact lossless JSON inside the block to retain null
upper bounds, exact decimal strings and arbitrary precision. Labels preserve
`UNKNOWN`, `SAT` and `UNSAT` separately. The packer requires exact agreement
between the source records and index, including expectation conflicts.

`cases.sha256` is an independent digest of the original manifest and every
original case, **in manifest order**. Each contributes its UTF-8 path relative
to `tests/`, a zero byte and the 32-byte SHA-256 of the exact file. Hashing
includes labels, recipe order, formatting and evidence references. For the
other two volumes the original per-file hashes remain in their manifests.
Changing compression settings need not alter any of those identities.

## V2 order bank

`v2/` is self-contained. It holds the original questions and the judge's
references in separate CGPK files. The compact transfer program, its ZIP
wrappers, previous solver runs and scratch files are unnecessary. Use Python
3.10+ with the standard library. No generator, answers or sidecar graphs are
required by the question reader.

| Input volume | Prefix | Questions | SAT | UNSAT |
| --- | --- | ---: | ---: | ---: |
| 100k-me | M | 50,000 | 41,696 | 8,304 |
| 100k-other | S | 50,000 | 33,721 | 16,279 |
| hard-me | H | 12,500 | 8,160 | 4,340 |
| hard-other | K | 37,500 | 22,773 | 14,727 |
| expert | E | 50,000 | 50,000 | 0 |
| Total | | 200,000 | 156,350 | 43,650 |

`catalogs.cgpk` preserves 20 network JSON documents with their metadata.
An order with a null recipe list selects the full graph and requires an
explicit inventory. A list selects the original ordered subset. Only such
a subset can use null inventory to inherit source stock restricted to its
keys. An empty inventory means zero stock. Explicit stock cannot contain
external resources. Target quantities and coefficients must be positive
and fit signed 64-bit integers. Inventory can exceed that bound. The 1,000
Stargate orders are flagged in the expert table. They reappear under their
original IDs in the judge index with no second copy of their witnesses.

Each question table stores a checked permutation and a schema dictionary.
An ID is the original prefix and zero-padded ordinal. Rows are grouped by
catalog and family on disk for locality. Groups of at most 256 orders have
seven length-prefixed byte streams for headers, stock keys, stock units,
exponents, row shape, recipe or material ordinals, and coefficients. Network
stock units carry common factors as two four-bit exponents of 2 and 5.
The quotient is exact even when an exponent saturates. Network recipe
ordinals are delta coded. Synthetic pairs keep the original variable order
and the boundaries of both sides. `QuestionVolume.select(ids)` groups reads
by location and returns the requested order. `lines()` restores source
order using a temporary file, bounded by the largest decoded input shard.

`references.cgpk` stores the original labels, executable witnesses,
conditional bills and 50,000 split certificates. UNSAT refers to the original
stock. The attached word for a shortage uses the specified extra material.
The judge index also carries each source stream's ordered IDs and digest.
All five input streams, 20 catalogs, six reference streams including the
subset and one certificate stream occupy 644,846,899 decoded bytes. The
seven volumes total 101,425,972 bytes (96.73 MiB). Original gzip headers and
compression levels are outside the logical format.

### Read, verify and rebuild

```text
python tests/question_volume.py --get E000075
python tests/review_volume.py tests/packed/v2/references.cgpk --get E000075
python tests/test_question_volume.py
python tests/test_packed_orders.py
python tests/check_questions.py
python tests/check_questions.py --export build/orders
python tests/question_volume.py --build build/orders --base build/rebuilt
python tests/review_volume.py build/rebuilt/references.cgpk --build build/orders
python tests/check_questions.py --base build/rebuilt
```

The checker reads the original inventory and replays every run in order,
including its startup cost. The first and last funding checks cover every
prefix of the affine repeated transition. It verifies separating inequalities,
closure and forced-producer lower bounds for the negative labels. For the
expert split annotations it checks record association and cardinality. The
original independent reviewer was also used during migration to recompute
the mandatory-route bounds and forced splits. Neither check runs a solver.
The export destination must be new. A rebuilt tree needs no transport ZIP.

### Blind planner sample

Select explicit IDs or provide a UTF-8 file with `--ids`. The file accepts
whitespace-separated IDs in any order, including repeats. One JVM receives
the expanded models over stdin. The reader keeps the indexes, shared networks
and one batch of selected questions in memory. `--batch-size` defaults to 256
and controls input decoding only. Only the TSV output uses temporary storage.
The `--judge` switch reads references in Python only after Java exits.
The Java driver independently checks the returned physical word and its
alternatives against the original bindings. An incomplete decision stays
unknown. A contradictory decision fails the command. Zero workers runs
synchronously. Positive worker counts use the planning scheduler.

```powershell
$classes = "build/v2-driver"
New-Item -ItemType Directory -Path $classes -Force | Out-Null
python -c "from pathlib import Path; Path('build/v2-sources.txt').write_text('\n'.join(p.as_posix() for p in Path('src/main/java').rglob('*.java')))"
javac --release 17 -encoding UTF-8 -d $classes '@build/v2-sources.txt' tests/shared/java/org/cgse/core/PrimitivePlanOracle.java tests/regression/java/GraphFixtureRegression.java tests/benchmarks/java/PackedOrders.java
python tests/benchmarks/packed_orders.py --cp $classes --work 100000 --workers 2 --judge M000001 K000220 E000075
Set-Content -Encoding utf8 build/orders.txt 'M000001 K000220 E000075 M000001'
python tests/benchmarks/packed_orders.py --cp $classes --work 100000 --workers 2 --judge --ids build/orders.txt --batch-size 2
```

The Python driver treats `--work` as a per-worker allowance. One order
with four workers and `--work 400000` shares 1,600,000 work across all
of its branches. `--fixed-work` reproduces the old equal-total-work
comparison. Use `--time-ms` to add an equal per-order deadline. The default
has no time limit. Memory stays per order. The Java driver prints the
effective limits on stderr and still accepts raw total limits when invoked
directly without `--scale-work`.

For the two fixed 72-order large panels, see the
[parallel planning measurements](../../docs/parallel-planning.md).

### Optional service accounting

Use `--profile` with a fresh directory for each run. Repeated IDs retain
their input ordinals. Disable a service with `--disable` and its registered
algorithm ID. Repeat the flag to run an ablation of multiple services.

```powershell
python tests/benchmarks/packed_orders.py --cp $classes --work 100000 --workers 2 --judge --profile build/usage M000001 K000220 E000075 M000001
python tests/benchmarks/packed_orders.py --cp $classes --work 100000 --workers 2 --judge --profile build/ablation --disable graph.stock.local --disable graph.stock.local_cost M000001 K000220 E000075 M000001
```

* `orders.tsv` reports search and compiler ticks, their unassigned portions,
  tick scale, selection overhead, maximum concurrency and peak charged bytes.
  The totals include refused debits, as does the compact summary. Each
  ledger also reports exact admitted and refused ticks. A rejected batch
  can put the attempted count above the limit without granting more work.
  `cache_access_work` measures probes and transfers of existing data.
  `cache_preparation_work` counts admitted optional writes. Neither debits
  the compiler or search ledger. `cache_management_work` rounds their sum
  once and can be one unit smaller than the sum of the rounded columns.
  The service clock already includes these operations. Every order in this
  driver constructs a fresh catalog, so these values measure intra-order
  reuse. See `VerifiedRequestReuseTest` for cross-order transfers.
* `services.tsv` gives per-instance exclusive work, queue service, waiting
  and CPU time, memory observations, event counts, first verification and
  the same admitted and refused split for each service.
  Sum service search ticks plus other search ticks to check the order total.
  Check compiler ticks the same way. Relay ticks and queue credits are
  separate from work. Peak bytes are observations and cannot be summed.
* `changes.tsv` links accepted revisions to the producing service and
  records their budget position and delivery and proof status. Match
  `ordinal` and `channel` against `orders.tsv` to select the outer stream.
  A local search may emit its own revision 1. `improved` records a change
  of witness. `new_original_proof` records a new negative conclusion for
  that stream. Both flags may be set for a preview.

The default prints the compact order summary. Use `--no-metrics` for the
unprofiled path. It reports -1 for the unavailable verification timestamp.
The CLI uses a worker pool only when `--workers` is positive. Each order has
a fresh catalog and budget, even when the JVM is warm.

The pricing regression runs the same orders, then drives the resource-price
projection to completion for each order with a separate, equally capped
account. This covers failures that a winning strategy could preempt.
`pricing_excludes` reports whether exact verification excluded the original
stock. The driver rejects an exclusion of a replayed SAT plan. The late
judge also rejects it for a known SAT reference even if planning returned
UNKNOWN. The extra pass is outside the reported planning measurements.

```powershell
python tests/benchmarks/packed_orders.py --cp $classes --check-pricing --judge --work 1000000 --ids tests/benchmarks/panels/v2-pricing.txt
```

## Judge references

Keep a separate judge volume. Neither a case reader nor a production
solver needs this file. Use the test-only adapter on the review machine.

```text
python tests/review_volume.py build/answers.cgpk --build <review.zip>
python tests/review_volume.py build/answers.cgpk
python tests/review_volume.py build/answers.cgpk --get M000001
```

The `cgse-answers-1` directory assigns each original ID to a witness group
and a separate optional proof group. Each group encodes up to 128 records.
Four length-prefixed columns carry ordered metadata, unsigned recipe
ordinals, positive run counts divided by their per-witness GCD, and raw
route fingerprints. The metadata includes numeric types, the divisor,
original fields, annotations, conditional supplies and cut or chain evidence.
The codec preserves repeated steps and exact sequence order. Exact overlaps
across subsets are references. Conflicting copies invalidate the import.

`Review.lines(path)` regenerates the reviewer's uncompressed JSONL, including
original order. Verification compares every regenerated stream with the
digest computed on import. This checks storage only. Independently replay
every witness and check every claimed contradiction against the matching
question before relying on the labels.
