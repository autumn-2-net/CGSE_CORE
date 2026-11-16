Synthetic cyclic period scheduling fixtures, from the exact Python appendix of
`CGSE-cyclic-period-scheduling.md` supplied on 2026-11-16. These contain no player
evidence. `../generate_cyclic_period.py` preserves the appendix RNG calls and
independently replays its generated reference before emitting JSON. The solver
receives recipes and stock only, plus the fixed count vector in fixed tests;
the generated reference ordering is never passed to it.

Run `python tests/core/data/cyclic-period/regenerate.py` from the repository root.
`original.jsonl` contains all twelve original cases; each text file is a lossless
ordinary-port representation read by `CountPeriodPipelineTest`. Its first line
is node count, period length, and repeats; the second is stock by material index;
each following recipe line gives left index/amount, right index/amount, output
amount, and fixed count. The final line gives the finish recipe inputs.

Default Java checks exercise fixed counts and normal FULL on the 16/64 cases.
Arguments `fixed` or `full` restrict the entry; case names select larger cases.
`observe` records unresolved results without treating them as a passing oracle.
Every returned plan is independently replayed one primitive action at a time.
