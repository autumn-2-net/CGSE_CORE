# Integer search services

See [fixed-count scheduling](count-schedule.md) for order proposals,
partial-order reduction, complete-horizon encoding and their proof scopes.

`IntegerCountSearch` owns a partition of the order's count domain.
`IntegerCountBranch` owns one node, the current propagation and LP state,
its split witnesses, and one typed continuation for a proposed vector.
`CountBranchPortfolio` and `CountQuickSolve` submit independent cursors to
`AnytimeQueue`. The quick entry also serves restricted subproblems. An
active root companion owns its own cursor and borrows the immutable model.

Service names below have the prefix `count_`. Use full names with
`PlanningBudget.disableAlgorithms` **before** starting the order.
`CountAlgorithm` gives a shared family a branch name and a `quick_` name.
Disabling the branch name also disables its quick variant. View instances
have a separate `view_` namespace so an ablation can isolate a formulation.
Disable all relevant entry points when removing a method from an experiment.
A metric for common work such as `compile`, `bounds`, `assemble` or `verify`
tracks required work. A metric cannot disable a correctness check.
`quick`, `quick_bounds`, `quick_reduce` and `packing_compile` track
shared work. `quick_congruence` names the optional modular check in a quick
subproblem. `view_discovery` controls optional discovery of additional
views. Already registered services retain their individual controls.

### Quick domain handoffs

`CountQuickSolve` passes private endpoint arrays directly to Boolean
search and propagation. A domain check includes unused coordinates.
Reduction materializes the tightened endpoints once for its inverse map.
Saturated trials also own any added group rows. They still cannot export
negative results. Bounds, reduction and congruence retain their own
cursors. A spent visit returns before the next phase. Diophantine setup
runs on its own first paid visit.

`CountQuickDomainTest` exercises shifted boxes, cancellation and an empty
unused coordinate. Across 96 cycle controls with one-unit visits, crossing
into another phase on an exhausted grant fell from 40 cases to zero.
Four previously unresolved 32 KiB boxes gained checked points. On 768
small integer runs with independent enumeration, removing duplicate bounds
recovered 42 witnesses and four proofs at 512 units. All 131,072-unit
verdicts were retained. Total work fell from 356,655 to 300,421 across
both budgets. There were still 124 exhausted runs and 36 inconclusive
runs. A separate 48-run main-counts replay kept 30 witnesses and 18
proofs. It used 331,576 units versus 316,475 before the change, with a
peak reservation of 1,358,673 bytes versus 1,431,185. Two row orders of
one model accounted for most of the extra work.

## Ownership and evidence

- Detailed tracing starts each independent instance at first activation.
  A dormant declaration only resolves initial ties. Parking preserves the
  service clock. Withdrawal ends that instance, including its wait time.
  A request-level owner retires its queue after outstanding workers drain.
- The first producer of a count vector keeps its instance ID across
  inverse transforms, copies, physical replay and publication. A producer
  can retire before adoption. See `CountProducerTransferTest` for equal
  vectors on separate tickets and `CountQueueRetirementTest` for interrupted
  branches and unselected repairs.
- `CountShellSearch` retires the inner quick search before restoring the
  original coordinates. A spent visit leaves its result pending. The
  vector stays private until the residual schedule yields a word. Closing
  that schedule and its model leaves the owned word and count origin
  available to the next branch. Cancellation discards the pending lift.
  In `CountShellTransferTest` and its 16-case comparison, every inverse
  kept the sole producing event. Previously all 16 lost its identity.
  Direct work rose from 108,846 to 108,886 with the new handoffs. Against
  the concurrent review snapshot, 48 main-counts cases at each of 16,384
  and 131,072 units kept identical outcomes, aggregate work and peaks.
  Six cases still exhausted the smaller budget.
- `CountCursor.Binding` binds a cursor to its inverse coordinates. Deferred
  factories receive the box on their first paid visit. An idle binding can
  be retired without opening it. A completed binding retains the lifted
  point or local contradiction while a transfer yields. Repeated reads
  neither rerun the search nor charge for the point a second time.
- In a runnable search a slice ending produces `YIELDED`. A view waiting
  for physical feedback returns `WAITING`. A finished cursor may have
  no conclusion. The owner closes its workspace once, including a partial
  construction or a cancellation. Each instance has a single active owner.
  Branch retirement also drops the old inverse maps and LP basis coordinates.
- A **box** result below is either an integer point or a contradiction for
  the supplied rows and bounds. It requires an explicit `infeasible()`
  result from a proving cursor. A **proposal** can produce a point only.
  A restricted face, an unfinished partition or an exhausted workspace
  cannot close the parent. A proof from a transformed view must transfer
  through its declared semantics and scope. An order-wide negative result
  needs original-domain evidence or complete coverage of all child guards.
- A point resumes the joint count and physical search. `CountSchedule`
  orders the fixed multiset. `CountWitnessReplay` owns assembly and
  independent verification, including transfer of the plan's memory.
  Rejection resumes the typed continuation, for example a pending split or
  a fractional relaxation. A failed order for one sequence carries no
  general no-good. Proven startup or material conflicts can feed a guarded
  cut back to the count owner. A verified plan can be published while
  other guarded branches are still live.

### Branch rows and physical replay costs

`CountBranchRows` checks ordinary identity firings once per ordered model.
The first paid column visit covers its header and the port scans that fit
one work unit. Wider equal prefixes resume at the next port. Siblings can
take over this cursor, and an overlapping visit yields without holding a
monitor around material callbacks. Each accepted zero bound moves from
branch workspace into the model allowance. Branches already open reconcile
the overlap on their next visit.

The propagation input joins a frozen material snapshot, global identity
bounds and local guards in that order. The snapshot carries the exact
coefficient count. A later material edit first detaches the row list.
New cuts belong to the branch relaxation alone. The original material
proof still requires matching premises in the source model.

After a verified plan arrives the coordinator keeps only physical replays
that already started. `count_improvement` compares their priced word folds
with that incumbent before verification. No price is built on the path
to a first witness or an arithmetic proof. A mandatory prefix bounds the
opening from below. Seeds can increase it. Actual executions and net use
come from the fold, and the same opening bounds the resulting peaks.
Each sparse vector must cover every incumbent key before equality or
dominance is established. An incomparable or incomplete comparison leaves
the replay available. Changing the incumbent restarts the comparison.
Disabling `count_improvement` skips only this optional early retirement.

`CountBranchRowsTest` covers partial handoff, concurrent admission,
material replacement and the proof boundary. `CountReplayBoundTest`
includes 1,031 distinct inputs, one-work visits, cancellation, a work
limit, changing incumbents and reversed objective comparisons.
On the 2,304-column local admission case, a root and two children used
8,966 total work versus 13,574 at `37ed51d3` with equal peak storage.
On a separate 132-key press order, removing eager prices moved the first
public shortage proof from 211,568 to 208,224 work versus `077c27cd`.
Total work rose from 350,423 to 352,609. On a five-key count-only order
with recovery disabled, extra schedule visits raised the work to the
first proof from 7,014 to 7,269. The earlier limit leaves that run unresolved.

### Compiled domain admission

`CountShapeScan` visits the final endpoints and row entries once.
It retains the row iterator across grants. Matching admission accumulates
the exact maximum of each row on this same pass. Fixed coefficients enter
the maximum, but only free non-unit terms qualify the row. The reduced
view reuses the finished shape. Shifted Boolean preference and a necessary
test for the weighted LP use the same scan. The LP still checks its own
overlap and numeric conditions before opening.

`CountBranchPortfolio` registers each strategy once. An expired grant
after reduction leaves the compiled stage pending, so an already prepared
view may run first. Both primary and proof-only branches resume light
normalization between rows and resume shape classification between terms.
`CountShapeScanTest` covers a shifted signed box, fixed weights, missing
endpoints, different row orders, short grants, cancellation and reuse of
the reduced shape by identity.

In a recovery fan with one entry and 512 alternatives, the largest
observed step fell from 17,676 to 6,915 work units. At 2,048 alternatives
it fell from 70,668 to 27,651. All twelve fan, chain and duplicate-output
trials yielded checked words. At 131,072 work the 48 small branch trials
retained 30 witnesses and 18 proofs, with total work down from 302,452
to 298,607. At 16,384 work the same trials gained one witness, with
five unresolved. Peak reservation at that allowance rose from 1,059,313
to 1,221,357 bytes. One normalization row and optional equation
sparsification can still span a grant.

## Admission on the order's service

`IntegerCountSearch` registers a frontier and checks cancellation. Its first
scheduled visits discover the backward closure, build balances and attach
proofs. A source conflict and the full count tree can both advance the same
`CountOrderModel`. The graph owns that exact request until completion. A
withdrawn branch cannot close rows already adopted by the proof pool.
An interrupted builder publishes neither partial rows nor conclusions.

`CountClosureCompilation` keeps FIFO key order and the current producer
and input position. One frozen id-to-column table supports recipe lookup
and translates proof coordinates. `CountModelCompilation` preserves the
current goal and row, including balances with no input ports. A cache hit
can reuse coefficients. The new inventory, production requirements and
all changed rows still cost order work. Each supply or cyclic projection
owns its terminal goals. Demand builds its sparse producer index and
applies the next incidence on its own visits.

A support scout checks its original bindings against the destination
producer index during admission. `CountSourceMatch` retains a marker per
column until it has checked every local edge and every destination source
at the reachable keys. A custom index can omit one output edge of a
co-product. Seeing its recipe at a different key is insufficient.
Preserving startup stock also requires the same physical recipe sequence
and exclusions. Changed order can share checked clauses while the original
frontier remains independent. Transfer requires the same first occurrences
and ordered goals. An interrupted or declined match authorizes neither
transfer nor an original-order contradiction.

`CountClosureCompilationTest`, `CountModelCompilationTest`,
`CountPreparationTest`, `CountOrderModelTest`, `CountProjectionAdmissionTest`
and `CountTransferTurnsTest` cover one-unit visits, cancellation, exact
inventory, memory refusal, ownership and changes to the source index.
At 257 alternatives with distinct inputs, the closure still fits 49,952
bytes and declines with one byte less.

### First visits with cache writes disabled

One worker requested a single visit of one work unit, with 2 million units
each of search and compilation. The 512 alternatives each consume a
distinct input and return a shared tool with the target. Only the second
input and the tool are stocked. These are service units for the first
visit, including cache reads. A final indivisible operation can cross the
yield point. The remaining work resumes in later visits.

| Path | Cold before | Cold after | Warm closure before | Warm closure after | Warm rows before | Warm rows after |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Demand | 7,945 | 1.5 | 6,151 | 1 | 5,256.75 | 1.5 |
| Supply or cyclic stock | 3,843 | 1.5 | 2,049 | 1 | 1,154.75 | 1.5 |
| Scout transfer | 2,052.25 | 1 | 258 | 1 | 258 | 1 |

Cold transfer previously spent 1,794 compilation units on a second
closure. The matching cursor consumes only cache service. The transfer
test exhausts compilation before matching, then checks ownership after
resumption. Translation of actual clauses still costs search work.

The public graph probe used 256 reactions moving one token around a ring.
Each consumes one fuel. The finish needs the first two token types at
once. With stock views, count proposals, allocation and stock supply
disabled, the call registering the count tree fell from 1,674 service
units to 1. The count service retained all 643.5 cold compilation units
and 1,028 search units across 470 visits with preparation work. A warm
closure removed the compilation. Warm rows reduced search to 515.
With the other services enabled, registration fell from 1,033 to 3.
The probe stopped at the first tree dispatch. It measures admission only.

## Cache accounting in integer search

The request records lookup and transfer in `cacheAccessWork()`, and optional
retention in `cachePreparationWork()`. Both advance the worker's service
clock and are subject to cancellation and memory admission.
`cacheManagementWork()` combines their ticks before rounding. A failed key
comparison consumes neither search nor compilation work. A zero preparation
allowance still permits reading an existing snapshot.

| Owner | Matching or transfer | Work still charged to the order |
| --- | --- | --- |
| `CountCatalog`, `RecipeCountModel`, `IntegerCountSearch` | Source identity, key order, immutable rows and full closure boundaries | Current stock and demand, new rows and changed coefficients |
| `CountSessions` | Matching complete premises and recipe coordinates, transferring an existing conflict | Reconstructing a translated conflict and replaying changed premises |
| `CountRowTemplates` | Complete premises, column correspondence and exact transfer of a previously checked material row and proof | Deriving and verifying a row for changed coordinates or RHS values |
| `CountLpMatch` and LP owners | Saved dimensions, objective, coefficient and source checks, transfer to a private workspace | Changed RHS, numerical projection, factorization, pivots, exact verification and separation |
| `CountBounds`, equality and branching services | Pinned parent image, exact endpoint and mask comparisons, source order | New subscriptions, changed support, propagation, scoring and branch selection |
| `CountPackingLpProjection` | Membership of remaining basic columns, capacity order and equality of integer price vectors | Scale changes, exterior substitutions, price conversion, products and deductions for each box |

The branch acquires an evictable reference to its parent. `CountBounds`
pins the image only during a read visit. It checks all global premises and
the ordered assumption prefix before adopting an endpoint and its reason.
An unchanged model can resume the queued rows and the next signed edge.
A new singleton wakes subscribers. A joint guard or changed global order
rebuilds the index and runs the joint deductions again. Learned rows that
still apply can join the new index after the child's own deductions.
Looking up the row uses cache service. Wiring each new incidence uses
search work. Eviction can discard a partial index. Already justified
endpoint pairs stay valid, and a learned row accepted into the new
index can finish subscribing after eviction.

The numerical LP session can also continue when only its working matrix
fits. The caller retains the input rows during that solve. The session
keeps the operand references and a copy of the objective across visits,
checks them on resumption and releases the workspace when the solve ends.
The extra retention reservation is needed to keep a basis for a later
solve. `CountInterior` separately owns a fixed dense projection and
resumes it across pivots.

The catalog compares the cost of partial rebuilding with a lower bound
on a fresh pass. A cheap cold build can win even when most sources match.

The paid `CountBounds` pass records the reason for its contradiction.
`CountSessions` can copy the original material rows and guards reached
through that trace. If an ordinary interval sweep overwrote an earlier
source, it can retain the full material premises. An inference that needs
an unrecorded derived row stays local to the branch. Publication never
tries dropping a premise, repeating propagation or testing an execution
failure as an arithmetic conflict. The independent checker can replay a
supplied pair of opposite integer rows directly, including gcd rounding.
It does not look for such pairs among additional premises.

Complete count proofs require all old coefficients and a current upper
bound at least as strong. An unconditional exclusion has priority. When
the guard already uses the current coordinates, admission copies its
postings directly. A move outside the guard or a swap of equal coefficients
can leave it unchanged. An extended premise qualifies for paid local
replay only if every added column has an explicit `x <= 0` row. Counts
are nonnegative. Other extensions fall back to solving the current model.
This conservative check can miss reusable proofs.

Material proofs use local axiom numbers. After matching every supplier by
recipe id and coefficient, the reader compares each cited row and bound in
the current coordinates. An unrelated column or a different position in
the material catalog can leave the entire proof usable. The journal records
the current model width. `CountBounds` already normalizes each material
row, so a positive multiple of a single premise needs no second insertion.

The count tree starts with the exact matches. Changed proofs compete for
service only after a split or another root branch supplies a consumer.
`count_session_replay` translates a changed guard or checks an extended
premise. `count_material_replay` derives and verifies one combination of
material rows per visit. Each has its own switch and search charges in the
count owner's queue. Workspace pressure can discard the pending operands.
An unfinished proof licenses no inference. A verified plan ends this work.

Recovery matches the original ordered recipes, positive goal set, supply
set, graph mode and physical verification catalog. A view stores immutable
macro bodies. The first extension that adds a call takes a private copy.
`CountDerivedCompiler` uses the same `CatalogIndex` cursor as the public
catalog path. Only a requested view incurs compilation work. Concurrent
builders own separate cursors, and the first complete publication remains
available. A denied publication leaves the current compiler usable.
Priced fuel and other private views cannot populate the structural entry.

Two active records remain necessary when retention is disabled. A tuple
waiting for the same interface assignment subscribes to the sole live
projection. An archived proof keeps its delivery position for the same
publisher, target, journal, fact and revision. Checking these records
costs cache service. Building a projection, verifying a certificate and
importing the resulting fact still cost search work. An evicted receipt
requires a paid replay. With an 8 KiB journal, a duplicate export of the
same proof could otherwise leave a second reader without its fact.

### Matched controls

These checks use one worker and the fixture budgets. They describe the
named cases. Different service order, memory pressure and valid deductions
can change an end-to-end search even at equal order budgets.

* `CountCatalogRemapTest` independently rebuilds 6,230 rows. Replacing all
  sources costs 626 search units with either a donor or a cold start. A
  sparse request with additional goals costs 26 in both runs. On the dense
  overlap in `CountRowReuseTest`, order work falls from 127,072 to 29,488.
* `CountSessionReuseTest` adds a producer. With no raw stock, two supporting
  rows permit a checked extension costing 36 search units. With stock, the
  extension misses and spends zero search units on the prior proof.
* `CountLpCacheBudgetTest` changes the last coefficient. Cold and mismatched
  runs use the same order ticks in each mode. Dense uses 352, sparse 288,
  Boolean 4,160, integer 6,436 and exact 7,660. There are 16 ticks per unit.
* `CountSeedContinuationTest` transfers the parent between workers, drops
  the cache during a read or subscription and checks the resulting bounds.
  `CountPreparationContinuityTest` compares uninterrupted and short visits
  through grouped demands, capacity cancellation and signed feedback.
  The auxiliary projection can pause within a pivot column or a row pair.
  A new inequality enters the queue only after its last subscription.
  `CountNumericWorkspaceTest` checks a cold solve with no spare capacity
  for a retained basis.
* `CountDerivedCompilerTest` checks 32 recipes with one 66-output producer.
  Both first-use paths need 101 compilation units. The completed index can
  be read after both order accounts and available memory have been spent.
* `CountFactReadersTest` gives a second reader one final search unit.
  It can import an archived fact with a delivery receipt. After forced
  eviction it reaches the work limit before issuing a replacement proof.
  `CountInterfaceOwnershipTest` verifies that only the opening tuple pays
  for the shared projection. `CountLatticePotentialTest` checks 128 pivots
  with fresh, reused and write-disabled norm bounds.

## Parallel dispatch

The coordinator publishes pending count cuts before selecting a wave.
`Slice.searchWidth` and `compilationWidth` bound automatic fan-out by
ready jobs, paid service left with competing tickets and the relevant
request ledger. Width one runs inline. For each additional live model
the count tree checks workspace and propagation headroom. Exact cover
can reuse idle stacks. Edge compilation uses two existing scratch arrays
and funds only the extra lanes it can afford alongside all pending edges.

A FIFO slice tracks the larger of admissions and measured service across
account switches and suspensions. Independent workers inherit the same
remaining duration. At the next dispatch the coordinator also observes
the shortest remainder among the overlapping workers that paid service.
An empty return cannot turn admissions into work. Late receipts have no
access to the next visit. The request ledger charges each real operation
once across all workers.

After an exhausted visit the public `Slice.fork` still owes every explicitly
submitted partition. A queued supplier gets a new FIFO visit on dequeue
while the competing ticket's remaining allowance still applies. A stolen
branch stays on its worker's current visit. The dispatch, work and memory
checks are hints for parallelism. Actual debits enforce the resource limits.

`SchedulerDispatchRoomTest` covers fractional work, stage changes, partial,
empty and fully used visits, worker receipts and the final steal.
`GraphDispatchWidthTest` checks a ring under measured lane capacities.

## Entry points

The tables group algorithms that consume the same kind of input. Each ID
denotes a separate service unless marked as shared work. Each cursor stops
on its own point, valid local evidence, or exhaustion of its supported
search. A budget stop or unsupported representation leaves the box open.

| Entry and IDs | Required input, private state and transferable output |
| --- | --- |
| `IntegerCountSearch` and `CountBranchRole` — `tree`, `branch`, `root_learning_rate`, `root_lcg`, `root_integer_lcg`, `root_certificate` | The primary tree owns split and coverage state. Companions start at the root with a finite learning-rate encoding, lazy bounds, supported integer LP relaxation, or proving views. Exact domain conflicts and restored points can transfer. A companion ending does not complete a split. |
| `IntegerCountSearch` — `suffix`, `reachability` | Optional continuations on the current production model. Only independently applicable evidence can close a domain. |
| `IntegerCountBranch` — `bounds`, `compile`, `row_balance`, `congruence`, `capacity_congruence`, `zero_half`, `probing`, `obbt`, `branch_probe` | Shared bound propagation and reversible reduction precede row combinations, modular checks, binary cuts, domain probing and LP bound tightening. Each auxiliary retains its own scan or trial. Only valid deductions on the current guards transfer. Split scores only order decisions. |
| `CountBranchPortfolio` and `CountQuickSolve` — `boolean`, `cdcl`, `diagram`, `mitm` | Unit, order-encoded or finite boxes. Private Boolean trail, lazy bounds, diagram layers or sparse half sums. Box results. Learned conflicts travel through `CountMapping.Archive`. A saturated quick trial exports points only. |
| `CountDomainSearch` — `domain_lazy`, `domain_symmetry` | The domain ticket can use lazy integer bounds when the literal array cannot fit. If the Boolean search leaves the domain unresolved, the activity cursor can try independently checked lex leaders after mapping its conflicts and freeing the first matrix. These disjoint continuations keep the original ticket and have separate cost and ablation IDs. Leaders and their learned clauses remain private. |
| `CountStructureSearch` — `cardinality`, `bin_packing`, `cover_search`, `residual_fit` | A shared width scan admits one-word cardinality masks, binary bins, unit-width covers or wider residual fitting. Cardinality, bins and covers can close their box. Floating residuals seed a checked proposal only. The latter two are mutually exclusive branch services. |
| `CountBranchPortfolio` — `scale`, `groups`, `network`, `components`, `conditioning`, `separator`, `partition` | Scaling and partition guesses are proposals. Group maps, exact flow relaxations, independent components and finite separator enumeration may prove a box. Unsolved components can pass a partial assignment to conditioning. Guessed fixings suppress its proof. Quick subproblems also offer network, components, separator and partition. |
| `CountDiophantine`, `CountJump`, `CountQuickSolve.SourceFaces`, `CountPacking` — `diophantine`, `jump`, `source_face`, `packing` | Bounded equations, jump moves, trial source faces or packing proposals. Each owns its point and traversal. Direct symbolic projection can defer repeated face expansion while independent searches remain ready. Enumeration releases that dependency. |
| `CountLpSearch`, `IntegerCountBranch` and `CountQuickSolve` — `lp`, `lp_probe`, `exact_lp` | Reduced LP and supported probe, exact tableau or revised basis. Share checked cuts, points, prices and basis hints in their own coordinates. A numerical estimate alone cannot close an integer box. The exact result supplies either a contradiction, a point or a fractional split. |
| `CountSeparation` — `cover_cuts`, `clique_cuts`, `rounding_cuts`, `gomory` | Independent cursors on one exact fractional optimum. Original structural rows supply rank-one rounding. The shared owner consumes applicable inequalities and reoptimizes. A separation round may find no cut and still leave the box open. |
| `CountRepairPortfolio` and `CountNeighborhood` — `rounding_repair`, `diving`, `lattice_repair`, `lattice_face`, `neighborhood`, `failure_repair`, `neighborhood_binary`, `neighborhood_relaxed`, `neighborhood_incumbent`, `neighborhood_pump` | Private face, rounding, lattice or pump state from a fractional point, failed allocation or incumbent. Proposal only. With an incumbent every method receives the same strict objective row. A non-improvement cannot terminate the improving search. |
| `CountRecovery`, `CountExecution`, `CountSchedule`, `CountWitnessReplay` — `recovery`, `place_omit`, `place_conservation`, `place_siphon`, `place_trap`, `schedule`, `assemble`, `verify` | Original recipe columns, physical quantities and startup conditions. Place-set separators own their subsets. Only rechecked resource constraints transfer. The order and verification cursors keep separate progress and must return a physically valid plan. |

The learning-rate companion requires ordered literals. A width or memory
refusal ends this companion without evidence. It used to silently start
the same plain lazy bounds search as the activity owner. On 36 direct
pairs (unbounded, 17-bit shifts and 40-bit shifts, both row orders), the
two paths returned identical points, proof flags, visits and charges.
The primary cursor retained all 18 points and 18 contradictions with
12,920 work. The companion spent 64 work declining those representations
instead of another 12,920. This measures duplicate invocations on a shared
box. A complete order may have offered only one owner, so those savings
are not a full-order speed estimate. See `CountDomainEncodingTest` for
finite learning, explicit ablations and a memory race at PB admission.

## View and nested services

`CountViewSearch` schedules one family share for equivalent forms of a
service. `CountViewDiscovery` admits cursor instances on immutable views.
`CountViewCursor` retains bound, cut and conflict revision cursors per
instance. A consumed prefix never acknowledges future publications. The
producer ID, view and receipt ID travel with the restored point. Feedback
identifies a physical witness, rejection, verified plan or unknown result.
An adopted finite cursor must match the rows and bounds exactly.

The branch defers its order encoding while a live PB or lazy domain solver
works on an equivalent view. A pending point must receive physical feedback
before this decision changes. If those services retire without settling the
box, the branch can admit the encoding on its next visit. A jump proposal
alone has no such coverage. In `CountBranchViewAdmissionTest`, each edge
of an odd cycle permits at most one endpoint, and the sum requires a strict
majority. With only the branch domain search and jump view enabled, the
5-, 7- and 9-column models went from three open results to three proofs at
100,000 work and 16 MiB. Total search work fell from 36,119 to 7,904.
Peak charged memory rose from 326,420 to 336,928 bytes. A jump alone still
leaves the models open. The neighboring demands retain physical witnesses.

A family gate disables all of its implementations. Traces and candidate
receipts identify the selected leaf. Disabling a peer removes it from
admission decisions too. In `CountViewServicesTest`, the weighted join
on the equivalent coordinates of `x + 12y + 24z = 60` remains available
with the finite separator and the reduced-coordinate join disabled.
Previously those disabled peers still suppressed it. On the same 48 signed
and 72 forced branch runs as the service-lifetime controls, splitting the
view labels and correcting peer admission preserved all 72 witnesses and
48 proofs, costs (316,475 and 534,470 work), and per-run peak charges.

| IDs | Entry, admissible inputs, state and evidence |
| --- | --- |
| `view_lcg`, `view_locks`, `view_integer_lp`, `view_pb` | Lazy bounds with optional lock or integer LP guidance, or a supported pseudo-Boolean encoding. Box trail and learned rows. A transferable contradiction requires checked coverage. |
| `view_finite`, `view_mitm`, `view_resource_flow` | Finite separator continuation, half sums or resource network. A covered search or a valid infeasible relaxation can refute a view. |
| `view_transport`, `view_jump`, `view_integer_lp_hint`, `view_relaxation_neighborhood` | Transportation, jump point, numerical scout or a retained LP neighborhood. Reusable points and priorities only. |
| `view_grouped_partition` family | `view_grouped_scalar` solves the single capacity dimension by group DP. `view_grouped_vector` solves multi-dimensional residual bins. One layout scan selects the representation. Both yield proposals checked against all original rows. |
| `view_tight_face` family | `view_tight_routes` retains finite row supports, `view_tight_basis` eliminates a modular matrix, `view_tight_box` intersects intervals. The chosen cursor shares the same family slot. A contradiction on a trial tight face leaves the original box open. |
| `view_ratio_parameters` | The primary root passes ratio coordinates to one branch ticket as soon as the forest is ready, including on open domains. The ticket owns parameter search and checks proposals against the original rows. Both the view family and leaf gates apply. |
| `view_priced_table`, `view_equality_support`, `view_equality_domains`, `view_equality_message` | Priced table, support sets or equality messages. Each retains its own row indices and partial choices. Restricted search yields proposals. |
| `packing_core`, `packing_population` | Capacity view with prices and ranked columns. See [packing services](packing-services.md) for the parent pool, genetic, local, pair exchange and face services. |
| `lcg_tree`, `lcg_difference`, `lcg_cycle`, `lp_lcg`, `lp_repair_hint`, `lp_core`, `lp_proximity` | `CountLcg` retains the proving trail while optional difference and cycle separators produce checked deductions. `CountLpSearch` can obtain a point and prices from the tree or from a standalone numerical root. Restricted misses remain local. |
| `subset_exact`, `subset_closest`, `subset_lattice`, `affine_enumerate`, `affine_kernel`, `jump_walk`, `jump_exchange` | `CountMeetInMiddle` retains its exact subset search. Closest and lattice offers are proposals. `CountAffineLattice` owns integer coordinates and the residual kernel. `CountJump` owns a move trajectory and an optional exchange scout. |
| `component_quick`, `component_scale` | `CountComponents` retains an independent component map and restores local points to the original columns. Only an exact component contradiction excludes the corresponding box. |
| `separator_table`, `interface`, `interface_tuple`, `interface_assign`, `conditional_lcg`, `conditional_affine` | `CountSeparator` can use finite bucket elimination or cutset decomposition. The cutset requires its assignment producer, tuple service and at least one conditional solver. The affine proposal can run on declared bounds alone. Only complete tuple coverage with valid local contradictions can refute the box. |
| `vector_match`, `vector_affine`, `vector_centered`, `vector_relaxed`, `vector_repair` | `CountVectorPartition` and `CountVectorNeighborhood` retain bin choices and a residual box. Only an exact residual contradiction may transfer under those choices. |
| `proposal_demand`, `proposal_cycle`, `proposal_tree`, `cyclic_forward`, `cyclic_reverse` | `CountProposals` shares immutable terminal rows. Demand, conditional cyclic direction and count tree keep separate overlays. Cyclic startup belongs to FULL only. A word requires independent physical replay. |
| `supply_corner`, `supply_pricing`, `terminal_lots`, `terminal_model`, `terminal_jump`, `terminal_restricted`, `terminal_unrestricted`, `transfer_backward`, `transfer_exchange`, `transfer_bound` | `CountSupplySearch`, `CountTerminalBalance` and `CountTransfers` work on offers, ending debts and transfers. A proposed payment or transfer must be repriced with its schedule. A restricted miss never becomes a global lower bound. |
| `payment_prefix`, `payment_seeds`, `payment_mix`, `payment_loan`, `payment_sources`, `payment_balance`, `payment_prune`, `payment_period`, `payment_transfer`, `payment_fund`, `payment_openings`, `payment_entry`, `payment_masks`, `payment_fresh`, `payment_order` | `CountPayments` owns one current bill and individual optional move cursors. Prefix pricing is required. Repricing coalesces descendants of a stale leader while preserving validated alternatives. |
| `lot_proposal`, `lot_integer`, `reorder_fixed`, `reorder_demand` | `CountLotMix` and `CountReordering` retain model-specific proposal state. A restored point or order still needs replay. |
| `burn_greedy`, `burn_fixed`, `burn_counts`, `burn_rounding` | `CountRecoveryFuel` first prices burns at fixed run counts by fuel saved per catalyst. The fixed integer solver can run independently. Two joint searches can also change the run counts. All four produce proposals for one opening stock. A miss cannot exclude the original model. |

The two joint fuel searches share one queue slot. Each reserves its own
trail on its first visit. The fixed solver delegates to the quick queue.
Disabling both services for either model skips even an uncached count
index for that model. Otherwise a private cursor indexes the shared word
once and passes the required counts to the model. After a funded choice,
the allocation retires the solvers before restoring the word. It transfers
storage and producer identity only on completion. A missing catalyst,
cancellation or failed transfer leaves no private result charge.

`CountRecoveryFuelTransferTest` uses two routes competing for four catalyst
units. Saving five fuel for three catalyst can prevent saving the required
six for four. The fixed solver and either joint service recover the latter
choice in both recipe orders. In 356 comparisons covering both orders,
missing seeds and memory pressure, verified words rose from 266 to 270.
The four gains were greedy lifts with 5 or 6 KiB available. Aggregate work
rose from 60,210 to 64,178, including previously uncharged indexing.
The maximum unpressured reservation stayed at 47,105 bytes. With no seed,
the old fixed and joint paths transferred 1,280 and 2,560 bytes respectively
for discarded proposals. Both now transfer zero.

Each conditional block is keyed by exactly the cutset coordinates in its
rows. The opening tuple owns the search until it settles. Other tuples
with the same key wait for the point, scoped contradiction or unresolved
outcome. In `CountInterfaceOwnershipTest` a disjoint star yields two
assignments with an identical odd-cycle block. On 20 paired runs with
5–13 cycle vertices, both row orders and two demands, both revisions
retained 10 points and 10 proofs. Five points changed on the star.
Total proof work stayed at 24,554 units. Positive search work rose from
23,302 to 23,417 units. Peak memory stayed at 149,576 bytes. The new
ownership rule leaves one tuple forwarding work to the shared cursor.

The two LP repairs can also run independently. Normally they reuse
`lp_lcg`'s relaxation. If that tree is disabled or its workspace is
unavailable, `lp_repair_hint` runs one resumable root relaxation on
the same reversible columns. It opens only for an enabled consumer.
Proximity needs a point and core ordering also needs prices. The root
exports no proof. The expanding core may refute the box only after exact
coverage of every free column. A tree that stops for lack of space leaves
already admitted repairs runnable.

`CountViewCursor` imports root bounds, guarded conflicts and linear cuts
through three independently scoped streams. With a proof journal attached,
the first reader verifies and archives the affine implication. Other
readers of the same immutable destination can reuse that receipt. Each
solver still checks the fact against its own premises before accepting
it. A receipt belongs to one publishing pool, destination, journal and
fact slot. Stronger bounds require a new revision. A blocked reader keeps
its own receipt while the shared index can yield its memory to the runtime.

`CountFactReadersTest` covers the implication `2x <= 3` → `x <= 1` with
three independent readers and an 8 KiB journal. All three now import the
fact after one export. The test also replaces the journal, tightens a
side, switches models and reclaims the shared index. Across 144 comparisons
with 1, 4 or 8 columns, both row orders and eight journal sizes, successful
imports rose from 400 to 576. Independently replayed affine certificates
fell from 400 to 192 and work fell from 311,180 to 280,840. The index held
at most 288 bytes in these cases. Small journals can still truncate.

The view cursor checks its inherited grant after setup and each paid
import. If a reader is short of memory, the solver may keep advancing
with the facts already accepted. A producer can acknowledge its own
root publication only if it owes no previous delivery. On retirement
the view drops both bound readers, including the recorded proof reader
that holds a reference to the solver.

`CountViewGrantTest` exercises these handoffs with unit grants, memory
pressure and an older unread bound. In 160 single-engine comparisons,
148 first visits previously proceeded to solving after setup had spent
the grant. The revised visits all respected that boundary and retained
160 checked points. Total work fell from 189,272 to 173,536 while turns
rose from 608 to 719. In separate weak-reference checks, nine of 36
solvers remained reachable through retired views before the change.
All 36 cleared after it. The 48 small branch outcomes at each allowance
remained unchanged from the compiled-admission comparison above. Their
work rose to 303,279 at 131,072 and 284,693 at 16,384.

`lattice_face` gates the lattice variants and their common preparation.
The independent diving task remains eligible. Turning off `vector_repair`
skips the projected affine searches while keeping both interior roundings
and direct LP rounding available. A successful projected bin retains the
repair ticket through copies. Complete allocations still require every
bin and an original-row check.

In `CountIntegerLeafServicesTest` even columns of a weighted Boolean
box satisfy the supply and demand rows exactly. A 64-run comparison
included disabled LP, lattice and vector services. Disabled tasks still
ran in 44 baseline cases and zero revised cases. The 20 enabled controls
kept the same outcomes, work and peaks. With the tree disabled, proximity
found 12 of 12 points and the priced core found two. The other ten boxes
yielded no usable price for that core and remained unresolved. Under a
2,000,000 work and 16 MiB limit, a sibling leaving 24, 32 or 40 KiB at
admission previously lost all six 20-column points across two row orders.
All six were recovered after release. Leaving 8 or 16 KiB still prevented
admission on both orders.

Names such as `lcg_tree` and `jump_walk` identify the
primary continuation when a companion competes. Disable the owning service
to remove the continuation. Optional companions can be disabled separately.
An attribution name for a mandatory phase does not create another solver.

## Controlled checks

`CountServiceLifecycleTest` covers idempotent terminal receipts, deferred
construction and release, explicit view disablement, attribution, restricted
quick trials and strict incumbent improvement. `CountStructureAdmissionPressureTest`
covers wide, shifted and unsupported boxes. `CountStructurePaidCloseTest`
checks the last charged proof step. `CountCyclicStockSearchTest` compares
a restricted cycle service against explicitly disabled competitors.

The following local checks compare `7dd2c358` with `56798ec3`. The candidate
includes concurrent runtime and graph work. Rows count executions across
orders and budgets, so repeated variants are correlated. Work is the sum
of reported search units. Peak is the maximum request-accounted bytes.

| Suite | Witness / negative / open, before → after | Work | Peak bytes |
| --- | --- | --- | --- |
| Quick, 768 runs | 166 / 396 / 206 → same | 354,443 → 356,655 | 219,820 → 289,436 |
| Views, 192 runs | 55 / 61 / 76 → 56 / 63 / 73 | 135,212 → 133,888 | 302,943 → 302,943 |
| Signed boxes, 48 runs | 30 / 18 / 0 → same | 305,702 → 318,445 | 1,171,309 → 1,346,969 |
| Physical graphs, 52 runs | 48 / 3 / 1 → same | 5,276,718 → 5,370,673 | 17,430,865 → 17,430,865 |

Quick and view runs used brute-force checks, reversed rows, 512 and 131,072
work, 2 or 16 MiB and slices of 1, 31, 256 or 100,000. Quick open includes
36 unsolved trials and 170 budget stops. Signed boxes used 131,072 work,
64 MiB and independent enumeration. Physical graphs used one worker,
1,500,000 work, 256 MiB and `GraphFixtureRegression.review`. Published
statuses, bills and negative flags matched. The largest individual work
increase was 77,435. These small checks cannot establish corpus speedup.

Two forced ablations isolate tradeoffs. With most other strategies disabled,
the LP comparison went from 22 witnesses and 16 proofs to 23 and 16 on
48 runs. Two formerly stopped runs solved and one witness reached its
limit. Work fell from 2,509,468 to 2,295,204. Separating unrestricted
rounding on derived cuts had instead reduced the result to 19 and 15.
The retained rank-one variant starts from structural rows.

On a separate 72-run branch comparison at 65,536 work, a purely serial
CDCL path gave 42 witnesses and 30 proofs. Registering diagram and exact LP
as peers lost one proof before accounting for live domain learning.
Giving an advancing full-domain trail the same focus as a covering view
restored all 72 outcomes. Work rose from 398,045 to 534,470 and peak bytes
from 578,352 to 994,016. This isolates a cost of extra competing methods
without the ordinary fast paths. Both experiments used intermediate
pre-change controls because the original baseline lacked service switches.
