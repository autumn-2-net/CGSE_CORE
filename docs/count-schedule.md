# Scheduling a fixed count vector

`CountSchedule` receives physical recipe bindings, exact run counts, the
opening inventory and the external supplies of one compiled model. A word
has to pay every gross debit before crediting the outputs of that firing.
An executable word is a candidate for assembly. The enclosing request still
checks production, seed requirements, delivery and its own recipe domain.

## Services

Set full service names with `PlanningBudget.disableAlgorithms` on a fresh
request. The initial order owns one productive scan. A probe of its
repeated window can suspend that scan and return to the same marking.
Partially funded starts can offer recurrence immediately. Once the initial
order and its feedback repair have stalled, applicable independent
proposals enter `AnytimeQueue` together. A chain can run before the
remaining order rotations finish. Each ticket draws from the same request
and the remaining outer visit. Rejected proposals leave sibling cursors
and payments intact. If a scan cannot retain its next program part, it
releases its private word and offers the other applicable proposals. A
permanent shortage ends the available work without a polling loop.

| Service | Inputs and private progress | Output and exhaustion |
| --- | --- | --- |
| `count_schedule_order` | Physical batches, readiness, repeated passes, feedback repair and rotations | A funded word or a failed order. An impossible first or last firing closure can exclude the multiset. |
| `count_schedule_recurrence` | Active frequencies, ordered insertion and a nested summary | A checked repeated program on divisible layers. A miss leaves other orders available. |
| `count_schedule_period` | A suspended window or a component, its prefix, beam and suffix | A checked complete word. A blocked endpoint can exclude the multiset. An exhausted beam cannot. |
| `count_schedule_chain` | Primitive summaries, private stock, route discovery and remaining runs | A funded chain order. Stocked-phase recovery uses this control too and produces only an opening prefix. |
| `count_schedule_por` | Forward marking, remaining counts, stubborn closure, sleep sets and pending states | A word or an exhaustive fixed-count conclusion. A refused label leaves the result open. |
| `count_schedule_reverse_por` | Reversed actions, exact final inventory and fresh directional state | A word in original order or a fixed-count conclusion. Negative finite final stock is impossible. |
| `count_schedule_bounded` | Complete horizon, per-slot and per-action equalities, prefix debit rows and replay cursor | An independently replayed word or a complete-horizon contradiction. Requires `count_cdcl`. |

The ordinary scan can continue on its initial caller when it has no
competitor. Required physical checks remain active in all configurations.
An indexed, positive-only order stays restricted to that requested order.
Small multisets may enter exhaustive search before all rotations. If the
first workspace request fails, the unused rotations remain available.
Batch-dependent debits cannot use single-firing exhaustive encodings.

The forward and reverse reductions and the complete horizon are alternative
exhaustive encodings. Only one is eligible at a time, after the constructive
orders have finished or declined. A disabled encoding contributes no
evidence. A conclusive exhaustive result ends this search. A refusal hands
the same request to the next enabled encoding. The owner never equates an
empty ready set, a lost reservation or a timeout with a proof.

## Ownership and checks

* `CountSchedulePor` borrows the marking workspace exclusively after the
  last scan. It shares the component index across directions. A direction
  retires its entire label table, pending prefixes and optional pair cache
  before the next one starts. The reverse action table and component index
  leave before horizon admission. A retained executable word keeps its
  unvisited alternatives until assembly accepts or rejects it.
* `CountBoundedSchedule` reserves the shape, indexes active ports, builds
  the exact prefix rows and dispatches the Boolean model under
  `count_cdcl`. `CountCdcl` verifies a completed assignment incrementally
  against every original row. A newly admitted exclusion invalidates that
  pending check before propagation resumes. A rejected fact preserves paid
  progress. After the assignment transfer, the Boolean search and rows are
  released before replay checks original debits and run multiplicities.
* `RegionCounts` repeats a refused recurrence only when the later schedule
  offers another chance to admit it. A completed miss on the same vector
  skips duplicate construction. Region conclusions stay on the selected
  projection. A stocked-phase prefix in `CountRecovery` keeps its own stock
  scope through lifting and validation.
* `CountScheduleContinuations` leases the same object exclusively to the
  next worker. Witnesses keep their physical producer by identity. A
  downstream rejection never turns a previously executable multiset into
  a conflict. `publishConflict` binds every original count coordinate,
  including zero-copy suppliers.

## Targeted comparisons

The following samples used one logical CPU and the same limits on both
sides. They cover fixed multisets and small branch controls.

* In 24 two-debit checks, the former reverse search produced five local
  words that failed independent replay. All 24 now agree with the finite
  stock bound. The external-supply control remains executable.
* Twelve independent transfers followed by a one-token split and a
  two-token refund reached 3,001 reverse labels at 3,000,000 bytes. The
  old handoff returned `UNKNOWN`. Releasing the retired search let the
  full horizon prove this multiset impossible. Two larger comparisons at
  3,300,000 and 5,000,000 bytes also recovered proofs. The 400,000-byte
  control still ends without a proof.
* For 720 seeded, independently enumerated runs at 65,536 work and 8 MiB,
  all 297 witnessed outcomes and 423 fixed-count exclusions were retained.
  Work fell from 232,703 to 223,237. Each final word had an attributable
  producer. At 512 work the 480 controls retained 198 witnessed outcomes,
  gained eight proofs and left 68 unresolved. At 48,000 bytes with 65,536
  work the two previously unresolved controls gained proofs.
* In 390 service controls, disabling all schedule strategies or allowing
  only the horizon with `count_cdcl` disabled gave 76 open outcomes and
  no hidden search. The other controls isolated each of the seven methods.
  At 544 suspension points each, cancellation, closure and one-visit
  memory pressure left balanced ledgers. Giving the other proposals a
  chance after a refused scan recovered two words and three proofs.
  Pressure yielded 116 words, 183 fixed-count proofs and 245 open outcomes.
* Removing the verification burst on a 64-firing catalyst reduced the
  largest one-unit visit from 6,432 to 1,040 ticks. A complete propagation
  or row compilation can still exceed a visit. The 48 small branch controls
  kept the same outcomes at both 131,072 and 16,384 work. Aggregate work
  at the larger limit rose from 303,279 to 303,598. At the lower limit,
  five searches remained unresolved.

`CountScheduleServicesTest`, `CountScheduleHandoffTest` and
`CountCdclVerificationTest` exercise the control, ownership and proof
boundaries. `CountReverseScheduleTest`, `CountBoundedScheduleTest` and
`CountCdclFiniteTest` provide independent differential checks.
