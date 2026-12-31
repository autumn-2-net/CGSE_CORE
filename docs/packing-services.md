# Packing search services

All IDs below start with `count_packing_`. Set full IDs in
`PlanningBudget.disableAlgorithms` before starting an order. Multiple instances
may run on different views. The names describe algorithms, not proof scopes.
`compile` and `price` attribute shared setup for `core`. Disabling `core` skips
this view and its dependent population. Disabling `population` leaves the LP
and all projected searches available.

## Scope and common inputs

`CountPackingStructure` extracts capacities, a target row and bounded columns
from a declared count view. It retains the original rows. The LP provides a
point, reduced costs, prices and a column ranking. Only a checked row
combination can become a shared constraint. Rounding, price order, an exterior
fixing and a failed projection cannot. A canonical witness must pass
`structure.accepts`, lifting and original-row checks, then independent physical
plan verification.

`CountPackingCore` registers applicable face searches with `AnytimeQueue` as
soon as the price point is ready. The LP itself may supply a checked point.
Each face owns its workspace and resumes where it yielded. The population can
take a detached prior before any face finishes. A rejected allocation leaves
the view undecided. Fixed-width searches can use at most 64 coordinates and
64 row bits per projection. Non-Boolean integer spans retain their LP and
genetic search, including the inverse coordinate transform.

### Retiring the price owner

An allocation refusal leaves a live core free to offer the same prices later.
If pricing finishes on the core's final visit, the view can take ownership
of the ranked columns, primal point, reduced costs and scales once. The
existing charge for those arrays moves with them. Closing the core releases
the tableau. The population ticket sleeps until the declared workspace fits
and stays asleep in proof mode. With no ready work the visit ends immediately.
Allocation still checks the shared budget when the ticket runs. Successful
admission or view closure releases the seed. A closed Boolean box, a disabled
population or a box without an enabled producer offers no seed.

The genetic task can run without a sampler prior. When an independent
sampler is the only producer, its prior is part of the initial reservation.
The sampler's own conditional tables remain separate optional allocations.

In `CountPackingHandoffTest` each of 64 integer columns ranges from zero
to two and the sum must lie between 32 and 64. The isolated price and
population services ran with 500,000 work units and 1 MiB. On both row
orders a sibling holding all but one byte previously lost the proposal even
after release. The retained seed takes 1,560 of the core's 23,640 bytes.
The recovered point sums to 64 and costs the same 2,962 work units as the
uncontended run. With 62,000 or 81,000 bytes free before core retirement,
releasing the tableau alone suffices on both orders. The test also checks
cancellation, disabled producers, mode transitions, one-time delivery and
sampler-only admission one byte below the measured input size.

## Boolean face searches

Prefix each entry here with `count_packing_face_`. Every projected point uses
the rounded LP exterior. Exhausting a restricted region is local. Each search
ends on a checked point, local completion, loss of its input or interruption.

| IDs | Private search and usable feedback |
| --- | --- |
| `exact`, `learning` | Propagation and pseudo-Boolean CDCL have separate tickets on one immutable, growing price prefix. Propagation can import clauses only on the identical rows and bounds. Either can run alone. Only a proven exhaustion of the entire Boolean box retires the same population. A closed word cannot suppress a larger box. Neither emits a global proof. |
| `pairs`, `paired`, `ordinal`, `interlace` | Rank-weighted half tables for singleton, companion, wider and interlaced exchanges. The rank window requires a full word and an encodable free mask. |
| `flips`, `wide`, `flexible`, `asymmetric` | Sparse left/right exchanges with three, four, free fractional or asymmetric paid edits. |
| `transfer`, `rounded`, `tail` | Fractional exchanges with a transferred coordinate, symmetric rounding or an asymmetric tail. A transferred bit can be paid only once. |
| `cell`, `center`, `slack`, `distant` | Paged matching on the LP split or a separately repriced center. The latter three retain distinct slack objectives and can narrow the window. |
| `distance`, `relaxation` | Propagation inside a local edit bound when a row bit is free, or LP search with a projected basis. No local exclusion or floating-point failure leaves the face. |

Exchange vectors are stored in pages. Rejected points do not allocate rows.
The median index is allocated after the left scan, using its retained size.
Only a complete index can answer a query. An interrupted build releases its
pages and carries no proof. A projection can relinquish heuristic tables for
physical replay. The growing exact prefix is never treated as scratch.

## Population and downstream tasks

`TaskGroup` owns topic lifetimes, wake-ups and closure. `AnytimeQueue` alone
selects ready tasks. Each input carries its view, producer, instance and
version. A successful poll retains the current loan across visits. Dropping
it, polling the next version or closing a cursor releases the loan. Derived
views retain their source until the final reader exits. Latest-only topics
coalesce unread parent cohorts, layouts and restart notices. Per-center and
completion events are delivered individually. A mutable fork has one owner.
All publications in this group are hints. A failed optional upload, lost race
or consumer EOF never changes feasibility.

| IDs | Inputs, search state and exit |
| --- | --- |
| `genetic` | Owns parents, random state and partly repaired offspring. Publishes the first parent immediately and superseding stable cohorts while searching. Runs until a verified point or caller stop. |
| `ordered`, `sample` | Each owns a conditional sample and suffix search from the detached LP prior. They can run without the genetic task. The shuffled sampler can rotate at a safe boundary after an epoch. |
| `layout` | One incremental construction of ranks, scales, votes and masks per accepted cohort. Shares the completed layout until its readers release it. |
| `walk`, `metric`, `ranked` | Separate whole-column walks using the same layout. The first two publish centers. A ranked continuation takes an exclusive fork. Local stalls can wait for a new layout or fork. |
| `pairs` | Seeds directly from a layout, then accepts local centers. Owns its bitmap and exact checks. Sleeps when its useful inputs run out. Distinct from the rank-weighted face search. |
| `diagram` | A restricted diagram uses the prior and first parent. A rejected completion may publish prices and reopen on disagreements. No truncation becomes a bound. |
| `section`, `consensus` | A cardinality section consumes prices and proposed seats. Consensus joins prices and cohort votes. Both own their search arrays and offer endpoints for validation. |

`TaskGroupTest` covers fan-out, versions, handoffs, joins, disabled or exhausted
writers, migration, cancellation and disposer failure. `CountPackingServicesTest`
checks independent service switches, source attribution, local scope and
memory pressure during page growth. `CountPackingClosedBoxTest` checks a
witness outside a closed word.
