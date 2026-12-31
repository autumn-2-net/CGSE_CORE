# Graph planning services

`GraphPlanningWork` owns one request, its immutable inventory and the
selected production domain. The compiler, source search, integer model and
physical ordering pass proposals in both directions. A failed replay can
change a binding or add a proved count restriction. There is no requirement to
compile every binding before delivering a plan. Captured slots use
`CapturedCatalog.Work` and share the same physical checks and plan channel.

## Sharing a verified route

A stock view and the order's publication channel can both supply bindings to
`graph.stock.support`. The receiver resumes an index cursor on its own turn.
It visits positive occurrences in a shared word without multiplying repeat
counts. A detached recipe must be the compiler's actual binding. A matching
identifier alone cannot change the set of available sources.

Only bindings and deficit keys enter the support search. The original
inventory, seeds and domain still decide whether the new combination works.
The expanded pool cannot change an in-flight count model. Incomplete pools
may deliver a replayed witness. They cannot close the whole order. Only a
full-domain, exact relay that covers every relevant producer can propagate
an original-stock contradiction. A cancelled transfer or an unavailable
index leaves the published plan in place. `SupportRelayTest` exercises the
handoff, restoration of headroom and independent replay.

## Scheduling and measurement

The graph's `SearchDispatch` uses `AnytimeQueue`. A `SourceStep` resumes a
single source cursor. It does not add a competitor each time it changes
stage. First activation starts the optional service clock. A parked proposal retains
its owner, current cursor and paid service until feedback. Closing the scope
also retires inactive tickets. An arriving worker can still pay for work
already done. It cannot restart a retired task.

Configure optional services with full IDs before creating work. To compare the same request with and without local rankings, configure a
fresh budget per run.

```java
budget.disableAlgorithms(Set.of("graph.stock.local", "graph.stock.local_cost"));
budget.enableAlgorithmMetrics();
// Run the order against the unchanged catalog and inventory.
var usage = budget.algorithmMetrics();
```

The tables give ID suffixes. A metric on a required operation is an
accounting label. It cannot turn off a correctness check. Measured search,
compilation, queue service credit and elapsed waiting have separate units.
Transferring verification cost to the proposing ticket affects fairness only.
Candidate ancestry uses identity and follows the selected word through
restoration. It does not retain the graph or the queue.

`PreparedCatalog.Build` charges the builder's account for each probe and
for publishing the completed compiler by reference. A separate scheduler
admission account keeps its own deadline and cancellation checks.

`GraphSolve` checks the shared demand program on its first admitted
step. A hit costs cache access work even with preparation disabled. On a
repeated topology, preparation can read a region header or the next port
before yielding. Only paid entries grow the retained table. A cancelled
order leaves the last completed port available for the next order.
Evaluating demand against current stock always uses search work.

## Concrete graph

Use the `graph.` prefix for these services.

| Entry and IDs | Input and applicability | Output, stopping rule and proof scope |
| --- | --- | --- |
| `GraphDomainCompilation` with `unit_flow`, `orientation` | An ACYCLIC request with ports needing orientation. Unit transfers additionally require the host's unit and flow contract. | The compiler accepts strict input-before-output bindings only. If neither optional ordering applies, structural ordering still filters all bindings. `AcyclicFlowReview` checks the concrete word and bill. Restricted failure never closes FULL. |
| `GraphSourceFrontier` through `source`, optional `source_scout`, `conflict` | Sparse deviations from default producers in the current domain. A scout can suggest opening a complete count search. | Try pending assignments once. A failed order is local. Only a proven source conflict can exclude all assignments containing it. |
| `GraphOpening`, `first_supply`, `stock_supply`, `opening.first`, `opening.price`, `opening.metered` | First production and physical payments over selected sources in a complete catalog. | Return a proposed order, a priced bill, a replayed period or a covered opening cut. Exhaustion without coverage stays inconclusive. |
| `GraphSolve` through `regions`, optional `bootstrap`, `series`, `return_series`, `coproducts` | A selected graph, its components, startup obligations, possible returns or shared outputs. | Resolve each demand in its own stock image. `GraphBootstrap` credits an accepted prefix to its tail and retains the original catalyst stock. `GraphCoproducts` jointly funds a DAG. Neither projection can reject the order. |
| `GraphStockViewPortfolio` through `stock_view`, `stock.support`, `output_view` | A stock view can defer an assignment until actual shortage. The joint support search and output projection can propose other assignments. | One external ranking share, distinct from joint support. Retain cheaper restart state on pressure. Consumer forks borrow the immutable compiled graph. A local dead end retires only that view. |
| `AllocationSearch` via `allocation.stock`, `allocation.demand`, `allocation.verify` | The stock walk (FULL only) and demand expansion compete by measured service on the same indexed graph. | A finished word pauses its proposer for mandatory replay. Rejection or workspace pressure retires only that proposer. With both disabled or exhausted the indexed DFS remains available. Local exhaustion proves nothing. |
| `counts`, `count_proposals`, `allocation`, `quantity`, `balance` | Integer amounts, activation constraints, material balances, trial allocations. See [integer services](integer-services.md). | Reconstruct and replay in original coordinates. Only full-domain bounds or independently verified closures can reject original stock. A balance solution alone cannot certify delivery. |
| `terminal_prices`, `positive_refill`, `receipt_exchange` | A payable terminal quote, a shortage, or an approved receipt with alternative payments. | Compare actual opening and missing quantities. Improvements require verification. A positive witness or an exchange that fails to improve never proves a minimum. |
| `PlanReuseVerification` through `replay` | A previous order or remainder with exact source bindings. | Reprice and replay against current stock. Drop rejected bindings or retire an idle replay on pressure. Scope of any prior bound is checked separately. |
| `ProgramPortfolio` through `program.trim`, `program.order`, `program.factor` | An approved word with removable runs, ordering opportunities or repetition. | Resumable proposals compete against search. Required assembly and replay check the changed word. Choosing a different leader in the same archive does not schedule the whole archive again. |

For a forced FULL order without explicit reserves, a first acyclic selection
with competing suppliers can try `series` before joint repair. Skipping
`series` still admits the joint services. A coupled component can admit them
before its first regional schedule. Each checks its own switch. The terminal
quote also requires an unsupplied target and no prior quote attempt or bill
from the enclosing capture. If the lot and balance passes cannot hand off a
shortage, the ordinary payment check can run alongside the repair. A stock
proof can retire the balance trial while pricing keeps its own ticket and
its checked offers. ACYCLIC never enters this joint search.

A request for an early payment makes `positive_refill` ready. Its first
turn pays for the target and reserve scan and holds the resulting prefix.
If a shortage proof needs that prefix for mandatory expansion, it takes
ownership of the existing cursor and retires the optional ticket. When
the ticket has yet to run, the expansion builds the prefix once. Once the
last turn settles, a completed quote or payment stops accruing both queue
and dependency wait time, even if the graph still owns its invoice.

The separately switchable ranking IDs start with `graph.stock.`. They are
`canonical`, `local_cost`, `local`, `batches`, `cost`, `ranked`, `quantity`
and `entry_cost`. The first enabled ranking checks whether source ranking
can matter. A consumer repair can then produce `consumer_cost` or
`consumer`. These rankings share immutable indexes. Declining a ranking
neither denies its siblings a turn nor removes a producer from the domain.

## Startup and feedback

| Entry | Choices and eligibility | Termination and authority |
| --- | --- | --- |
| `RegionSelection` | `graph.region.order` steps through selected rotations. Cyclic components can also try `graph.region.period` and `graph.region.counts`. | A known funded start can be used directly. A proposal with upstream debt goes back to its enclosing graph. Exact period failure only retires the period cursor. |
| `RegionCounts` | `graph.region.integer` and optional `graph.region.separator` operate on the selected balance rows. A connected ratio problem may try `graph.region.turnover` along with `graph.region.schedule`. | Separator evidence is local to those rows and goals. Repricing seed debt changes the model. Keep the previous word available while refining. |
| `RegionBootstrap` | `graph.region.reorder` uses the chosen firing counts. `graph.region.prefix` can add a missing start using the region's recipes. | Both need actual stock and a replayed tail. These trials do not shrink a deliberate parallel catalyst request. |
| `SeedPortfolio` under `graph.seeds` | Optional `graph.seeds.reschedule`, `graph.seeds.direct`, `graph.seeds.flexible` generate alternate payments and schedules. `graph.seeds.rotation` changes a selected period. | A proposal awaits physical feedback. An archived alternate cannot certify that all other choices are worse. |
| `SeedOptimization` | `graph.seeds.reorder` uses retained counts while general coverability considers other counts. `graph.seeds.pricing` prices proved support cuts when the disjoint packing bound may be loose. | Unknown attempts cannot raise a certified lower bound. One or two necessary supports already have an exact packing bound. A restricted witness is useful, its rejection resumes general search. |
| `BackwardCoverability` | `cover.backward` is the basic cursor. Eligible actions may also use `cover.forward`, `cover.pdr`, `cover.induction`. | Each closing arm owns its own proof over original arcs. A child closure cannot certify an unfinished parent antichain. A proof for one stock or startup box stays within that box. |

## Captured slots

Use the `capture.` prefix. The capture's symbolic domain retains the
admissible alternatives and the key transformation back to the physical
catalog. Exhausting a subset of bindings supplies no full-model negative
claim.

| Entry and IDs | Input and applicability | Exit and validation |
| --- | --- | --- |
| `CapturedCatalog.Work` via `demand`, `balance`, `forward`, `counts` | A symbolic order with frozen candidate slots. The stock-forward cursor uses reachable firings. Integer counts retain the demand and allocation equations. | Restore candidate slot assignments and order. A binding failure only feeds the cursor that produced it. A proved cut retains its own catalog and inventory scope. |
| `CapturedFlowAllocation` via `stock_frontier` | Actual supported physical payments can proceed alongside count search. | Park a paid walk when counts arrive. Rejection may resume that walk. A payment projection can close stock only with complete coverage. |
| `startup_probe`, `support`, `terminal`, `exchange`, `provisional_price`, `recovery` | Missing startup ingredients, terminal supplies, a provisional verified bill or a recovered physical state. | Keep the verified word during refinement. A saved price check resumes at its own cursor. Proof-producing work checks the original coverage separately. |
| `CapturedStateExpansion` via `state.forward`, `state.finite` | A state family can release a registered physical remainder. Probe reachable prefixes or freeze one finite candidate catalog. | Restore the original binding and replay physical state transitions. Only a verified positive result escapes this restricted view. |
| `CapturedCertification` via `word_price`, `projection`, `price_lp` | A complete order index and an open proof obligation. The word price also needs a paid word with alternative slots. The projection uses integer count rows. The LP separates stock or a reduced invoice. | Each strategy has its own ticket and can be disabled. Recheck prices against every original rule. Publish a projection only after all keys required by its claim are covered. |
| `CapturedProofWork` via `envelope` | A frozen order, verified admission and a remaining obligation after the first proof group retires. Startup claims require the protected keys from the original order. | The inductive cover runs on the remaining account. A failed or disabled cover leaves all prior claims available. |

The initial stock gate and the arithmetic for a proposed inequality
remain with the order. The optional searches share its budget and yield
independently. A quote or LP solution earns a candidate event first.
Only a checked price earns a constraint event, and only a new discharge
earns a proof event. Reopening saved evidence preserves the earlier
claims without counting them again.

For a single purchased unit the one-unit decrement is the original
stock box. The LP asks this question once. An admitted integer row
trace for that box can serve both claims with distinct scope labels.
Replay checks each label against its own obligation.

Captured producer, fixed binding and state hint probes share the request's
cache access counter. Exact key matching and transfers between equivalent
stock components use the same counter. Optional writes, including the
discardable demand table, consume the preparation allowance. The worker
observes all of this service even with search and compilation fully spent.
Constructing a missing binding, projecting current stock, recomputing a
component's deficit and restoring its assignment remain ordinary work.
An old key that fails to compare can cause a miss. Cancellation, conflicting
evidence and exhausted resources still follow the owning request's stop path.

## Fixed proposals and publication

`PlanFunding` computes the opening of a fixed program component by component.
With prefix deficit `p`, net change `d` and delivery plus final reserve
`g`, the opening is `max(p, g - d)` for nonsupplied keys. A reusable loan
can have zero net change and a positive prefix deficit. The value applies only
to the current order of operations. Other orderings can start with less.
`WordBindings` visits a compressed program without expanding repeats.
`PlanVerification` independently replays the selected word. It does not
search for alternative recipes or change any run count.

`GraphProposalReview` owns the proposal, physical replay, manufacturing
check and feedback. `GraphDeliveryReview` preserves an already verified
prefix of the alternatives while checking the next one. `RefillFrontier`
uses componentwise comparisons for dominance and separately chooses a
display preference. An admitted alternative requires no automatic search
restart. Only replayed candidates are handed to `PlanChannel`. A preview
and a proof about the original stock can coexist. Stopping the task never
converts local exhaustion into a global proof.

Every opcode in a submitted word must resolve inside the current recipe
domain, including the body of a zero repeat. `WordBindings` retains those
bindings for replay without charging their executions or seed loans. If
the same template later executes, the live visit activates it.

For a symbolic capture, a live support trial can deliver a checked bill
before another allocation produces a different one. Both enter the same
archive after stock and startup verification. The capture keeps the
support's binding ordinals available while the child continues searching.
An early estimate can rank two provisional prefixes. Once a priced
leader exists, a newly checked bill is visible beside it until the
ordinary comparison can select a replacement.
An interrupted review can return the published union without repeating
comparisons after the deadline. A restricted update to the same primary
keeps any stock proof already established by the receiving order. Its
siblings receive no such proof.

For equal bills the comparison includes both opening stock and final
reserves. A strict physical saving takes precedence even if another word
has a certificate that keeps it in the archive. The capture remembers
which support word passed startup accounting. A replacement can meet an
existing order price bound with its own payments and meet the explicit
reserve lower bound with its own checked startup. These comparisons yield
between keys. A cutoff keeps only the claims checked for that word.

`PlanningSubmission.poll()` withholds evidence after cancellation,
conflicting proofs or a fatal error, including when an asynchronous
callback wraps a previous resource stop. `join()` preserves the original
exception. `ProgressiveSubmissionTest` checks this at a suspension point
with a verified reduced-quantity delivery.

When a host clock or cancellation callback wraps a terminal signal in
`IllegalArgumentException` or `ArithmeticException`, `PlanningBudget`
propagates that signal before any candidate can be rejected or retried.
Asynchronous `CompletionException` values retain their original identity.

`PlanReuseVerification` and `CapturedPlanReuse` look up the saved source
IDs and host bindings in the current physical catalog before checking
funding. A static miss uses cache access work. Scanning additional names
does not launch ordinary search. Current stock, required seeds, physical
contracts, execution prefixes, production and startup remain paid checks.
`RecipeContract` compares slots in order and outputs by material, including
configuration returns. It can yield between ports. Extended comparisons,
extra decoding attempts and expanded execution words can still compete
with search. Capture charges compilation for fresh ordinal decoding and
holds the resolved binding's memory after its temporary domain closes.

On a replan, `ReplanProposal` can hold the saved suffix's bindings before
the main search cursor exists. If the first attempt stops here, the
request releases the partial proposal before starting ACYCLIC. The two
attempts have independent work limits and share the host's memory pool.

Rebinding uses physical outputs, so a returned configuration tool cannot
hide its provider. The original ID and binding take priority. If the
contract fails or that source disappeared, the first compatible provider
in the existing order can replace it. A captured repair skips a rejected
ordinal but can still use the sole choice in a replacement domain.
A sparse saved word can name a dormant template that
is absent from its execution counts. Only the bindings in that suffix are
needed. The first fixed trial can take the freshly assembled prefix summary
once when the compiler, budget and proposal are identical. It still checks
the providers, stock, startup obligations and delivery. Under memory
pressure replay can drop the summary and compute it again. A symbolic
trial decodes its own bindings.

JIT handoff probes the selected plan's execution graph and, on a miss,
its saved firing counts. A hit uses cache access work even when writes
are disabled. Preparing a graph uses the remaining cache preparation
allowance. Deadline expiry leaves the accepted plan available. Cancellation
still stops handoff. Runtime template reuse uses the executor's own account.

When a machine returns an unexpected but permitted state, the runtime
retires JIT analysis for the paused suffix. An inline receipt lets the
current dispatch finish recording its payment first. Remaining physical
receipts still belong to their original owners. Replanning waits for
those choices to settle. JIT retries an ordinary queue refusal, while
cancellation, conflicting evidence and fatal errors retire the affected
work even if the executor wraps them in a rejection.

## Targeted checks

- `PreparedCatalogDeadlineTest` checks the builder and admission accounts.
  `DemandCacheBudgetTest` and `DemandHandoffTest` check single-step orders,
  wide recipes, evictions and resumed preparation after cancellation.
- `AllocationFrontierTest` checks independent prefix ablation, cancellation,
  memory pressure, replay and algorithm attribution.
- `GraphServiceIsolationTest` and `CapturedServiceIsolationTest` compare
  one-at-a-time and combined ablations, replay deliveries and check proof scopes.
- `CapturedProofServicesTest` and `CapturedProjectionProofTest` cover
  independent service, interruption, cancellation, explicit proof
  continuation and reuse of a checked row trace.
- `CapturedCutPriceTest` and `CapturedPriceFoldingTest` check the producer
  of an accepted price and a cut before verification. `CapturedTerminalPricingTest`
  interrupts a cross-source comparison in both recipe domains.
- `GraphDeliveryReviewTest`, `FixedProgramAssemblyTest` and
  `GraphBootstrapInventoryTest` cover interruption, sparse funding,
  beyond-long amounts, startup loans and forced production.
- `ZeroRepeatBindingTest` checks inactive and shared templates in the
  current domain. `PlanningCallbackSignalTest` interrupts each callback
  in a fixed or captured solve, reuse, replan and final review.
  `CapturedRecipeDomainTest` checks cleanup of unfinished construction.
- `CapturedSupportArchiveTest` and `PublicationBoundaryTest` check early
  alternatives, recovered binding coverage and proof scope across
  deadlines, resource cuts, cancellation and delayed updates.
- `CapturedSupportCacheTest`, `CapturedIndexReuseTest` and
  `CapturedCacheFailureTest` check spent ledgers, stale host keys and the
  cost of recomputation. `JitExecutionGraphTest` covers first preparation,
  a warm lookup with no write allowance, deadline expiry and cancellation.
- `ReplanFallbackHandoffTest` checks interruption during rebinding on
  GRAPH and JIT, before and after restoring the job. It limits the pool
  to the measured recovery peak and checks the installed inventory.
- `ReplayBindingBudgetTest` compares the same cold and refresh limits,
  reverses provider order, interrupts wide comparisons and checks stale
  host keys, terminal signals and binding reservations.
- `ReplanPhysicalBindingTest`, `ReplanDormantBindingTest` and
  `ReplanFoldHandoffTest` cover provider order, renamed and retired
  bindings, and ownership of prefix arithmetic under tight budgets.
- `JitStateRetirementTest` follows a changed state through an outstanding
  return, reload and suffix replacement. `JitWrappedExitTest` checks the
  original signal and the workspace balance after a failed submission.
- `StockViewFeedbackTest`, `RegionBootstrapTest`,
  `CapturedStateRecoveryPipelineTest` and `SeedOrderContinuationTest` check
  rejected witnesses, state changes, deferred activation, retained siblings,
  resource release and stable queue clocks after close.
- `SourceBoundaryTest`, `AcyclicUnitFlowTest`, `CapturedPlanReuseTest` and
  `ProgramPortfolioTest` cover scoped source exclusions, restricted replay,
  stale bindings and optional improvements.
