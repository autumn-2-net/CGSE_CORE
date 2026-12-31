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
