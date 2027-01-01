// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** A guarded contradiction, rejected count vector or workspace refusal
 * cannot discharge another part of an inventory proof. */
public final class CountAnytimeTest {
    static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    static GraphRecipe<String> make(String id, String in, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
    }

    private static void odd(boolean reverse) {
        var rules = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var required = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 3; i++) {
            int j = (i + 1) % 3;
            stock.put("r" + i, 1L);
            if (i > 0) required.put("p" + i, 1L);
            rules.add(new GraphRecipe<>("make" + i, "make" + i,
                    List.of(new GraphRecipe.Slot<>("r" + i, 1), new GraphRecipe.Slot<>("r" + j, 1)),
                    Map.of(i == 0 ? "part" : "p" + i, 1L, j == 0 ? "part" : "p" + j, 1L)));
        }
        var b = budget();
        var compiler = new GraphCompiler<>(rules);
        try (var model = RecipeCountModel.create(compiler, "part", 1, stock, required, Set.of(), Set.of(), true, b);
             var execution = CountExecution.deferred(model, b);
             var owner = new IntegerCountSearch<>(compiler, "part", 1, stock, required, Set.of(), Set.of(), false, true, b, 0)) {
            var decisions = new PlanChannel<String>(1);
            owner.forward(decisions, PlanChannel.Scope.EXACT);
            var original = decisions.latest();
            // Both sides of x_0 = 1/2 are impossible. Derive both from
            // actual guards, in both orders. Neither is an unguarded proof.
            for (boolean positive : new boolean[]{reverse, !reverse}) {
                var guard = new ExactLinearProgram.Constraint(Map.of(0, positive ? ONE.negate() : ONE),
                        positive ? ONE.negate() : ZERO);
                try (var child = new IntegerCountBranch<>(model, execution, "part", 1, stock, required,
                        Set.of(), false, true, b, 0, List.of(guard))) {
                    BranchTurns.drive(child);
                    check(child.state == IntegerCountBranch.State.DEAD && child.assumptionsClosed &&
                            !child.proofContradiction, "wrong guard scope");
                    owner.publishContradiction(child);
                    check(decisions.latest() == original && !owner.confirmedInfeasible() && owner.result() == null,
                            "unregistered partition closed the owner");
                }
            }
            while (!owner.step()) {
                long paid = b.searchWork(), reserved = b.reservedBytes();
                var now = decisions.latest();
                check(now.plan() == null && owner.confirmedPlan() == null &&
                        owner.confirmedInfeasible() == now.status().originalInfeasible(), "inconsistent open receipt");
                check(b.searchWork() == paid && b.reservedBytes() == reserved && decisions.latest() == now,
                        "poll changed progress");
            }
            check(owner.infeasible() && owner.result() == null && decisions.latest().status().originalInfeasible(),
                    "three odd requirements cannot be covered by disjoint pairs");
        }
        check(b.reservedBytes() == 0, "odd partition leak");
    }

    static IntegerCountSearch<String> press(PlanningBudget b, boolean recovery, int extras) {
        var stock = new LinkedHashMap<>(Map.of("blank", 1L, "flux", 1L));
        var rules = presses();
        for (int i = 0; i < extras; i++) {
            String raw = "v" + i;
            stock.put(raw, 1L);
            rules.add(make("make" + i, raw, "plate"));
        }
        return new IntegerCountSearch<>(new GraphCompiler<>(rules), "plate", 1, stock, Map.of("die", 1L),
                Set.of(), Set.of(), false, true, b, 0, null, recovery);
    }

    private static List<GraphRecipe<String>> presses() {
        return new ArrayList<>(List.of(make("press", "blank", "die"), make("roll", "blank", "strip"),
                new GraphRecipe<>("stamp", "stamp", List.of(new GraphRecipe.Slot<>("die", 1),
                        new GraphRecipe.Slot<>("strip", 1), new GraphRecipe.Slot<>("flux", 1)),
                        Map.of("die", 1L, "blank", 1L, "plate", 1L)), make("press2", "blank", "die")));
    }

    private static void cursor(boolean funded, boolean recovery) {
        var b = budget();
        var journal = new CountProof.Journal(4L << 20);
        b.proofJournal(journal);
        var compiler = new GraphCompiler<>(presses());
        var stock = Map.of("blank", funded ? 2L : 1L, "flux", 1L);
        var seeds = Map.of("die", 1L);
        try (var model = RecipeCountModel.create(compiler, "plate", 1, stock, seeds, Set.of(), Set.of(), false, b);
             var owner = new IntegerCountSearch<>(compiler, "plate", 1, stock, seeds, Set.of(), Set.of(),
                     false, false, b, 0, null, recovery)) {
            var receipts = new PlanChannel<String>(1);
            owner.forward(receipts, PlanChannel.Scope.EXACT);
            for (String omit : List.of("press", "press2")) {
                var counts = model.recipes.stream().map(r -> r.id().equals(omit) ? ZERO : ONE).toArray(BigInteger[]::new);
                long held = b.availableBytes();
                b.reserve(held);
                try (var refused = new CountSchedule<>(model, counts, b)) {
                    check(refused.result() == CountSchedule.Result.UNKNOWN, "workspace refusal became a proof");
                } finally { b.release(held); }
                try (var schedule = new CountSchedule<>(model, counts, b)) {
                    while (!schedule.step()) {}
                    check(schedule.result() == (funded ? CountSchedule.Result.WITNESS : CountSchedule.Result.DEAD),
                            "the two simultaneous press inputs need two blanks");
                }
                check(!owner.confirmedInfeasible() && owner.confirmedPlan() == null && receipts.latest().revision() == 0,
                        "a private cursor decided the order");
            }
            while (!owner.step()) {
                check(!funded || !owner.infeasible(), "a live alternative was excluded");
                check(funded || owner.result() == null, "borrowed a future blank");
            }
            if (funded) {
                check(!owner.infeasible() && owner.result() != null && receipts.latest().plan() == owner.result(),
                        "missed the stocked press");
                PlanVerifier.verify(owner.result());
                PlanVerifier.verifyRuntimeInventory(owner.result());
            } else {
                check(owner.infeasible() && owner.result() == null && receipts.latest().status().originalInfeasible(),
                        "failed to close the original domain");
                if (recovery) check(journal.executions().stream().anyMatch(proof ->
                        proof.marked().isEmpty() && ExecutionProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED),
                        "original execution certificate did not replay");
            }
        }
        check(b.reservedBytes() == 0, "cursor leak");
    }

    private static void witness(boolean cancel) {
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, stop::get, System::nanoTime);
        var compiler = new GraphCompiler<>(List.of(make("press", "blank", "die")));
        try (var owner = new IntegerCountSearch<>(compiler, "die", 1, Map.of("blank", 1L), Map.of(),
                Set.of(), Set.of(), false, true, b, 0, null, false)) {
            var receipts = new PlanChannel<String>(1);
            owner.forward(receipts, PlanChannel.Scope.EXACT);
            while (owner.result() == null) {
                check(owner.confirmedPlan() == null && receipts.latest().plan() == null, "pending witness visible");
                if (owner.step()) break;
            }
            var visible = receipts.latest();
            check(visible.plan() != null && owner.confirmedPlan() == visible.plan(), "lost verified witness");
            PlanVerifier.verify(visible.plan());
            PlanVerifier.verifyRuntimeInventory(visible.plan());
            if (cancel) {
                stop.set(true);
                try { owner.confirmedPlan(); throw new AssertionError("cancelled read delivered"); }
                catch (CancellationException expected) {}
            } else {
                while (!owner.step()) {}
                check(receipts.latest() == visible && owner.result() == visible.plan(), "first receipt lost");
            }
        }
        check(b.reservedBytes() == 0, "witness leak");
    }

    /** Produce candidates in the compiler's original recipe coordinates. */
    static <K> IntegerCountBranch<K> proposal(IntegerCountSearch<K> owner, GraphCompiler<K> compiler,
                                               K target, PlanningBudget budget, String... ids) {
        var catalog = compiler.countClosure(target, Set.of(), Set.of(), budget).recipes();
        var sequence = Arrays.stream(ids).<PlanStep>map(id -> new PlanStep.Batch(id, 1)).toList();
        var word = sequence.size() == 1 ? sequence.get(0) : new PlanStep.Sequence(sequence);
        var names = List.of(ids);
        var counts = catalog.stream().map(r -> valueOf(Collections.frequency(names, r.id()))).toArray(BigInteger[]::new);
        check(Arrays.stream(counts).reduce(ZERO, BigInteger::add).equals(valueOf(ids.length)), "unknown binding");
        return owner.proposal(counts, word);
    }

    private static void improve() {
        var compiler = new GraphCompiler<>(List.of(new GraphRecipe<>("costly", "costly",
                List.of(new GraphRecipe.Slot<>("blank", 2)), Map.of("die", 1L)), make("cheap", "blank", "die")));
        var b = budget();
        try (var owner = new IntegerCountSearch<>(compiler, "die", 1, Map.of("blank", 2L), Map.of(), Set.of(),
                Set.of(), false, true, b, 0)) {
            var receipts = new PlanChannel<String>(1);
            owner.forward(receipts, PlanChannel.Scope.EXACT);
            for (var id : List.of("costly", "cheap")) {
                try (var branch = proposal(owner, compiler, "die", b, id)) {
                    BranchTurns.drive(branch);
                    owner.collectSettled(List.of(branch));
                    var result = owner.confirmedPlan();
                    check(result != null && result == receipts.latest().plan() && !owner.infeasible(), "missing improvement");
                    check(result.initial().equals(Map.of("blank", id.equals("costly") ? 2L : 1L)), "wrong price");
                    PlanVerifier.verify(result);
                    PlanVerifier.verifyRuntimeInventory(result);
                }
            }
            var best = receipts.latest();
            while (!owner.step()) {}
            check(receipts.latest() == best && owner.result() == best.plan(), "incumbent changed during cleanup");
        }
        check(b.reservedBytes() == 0, "improvement leak");
    }

    public static void main(String[] args) {
        improve();
        for (boolean flag : List.of(false, true)) {
            odd(flag);
            cursor(false, flag);
            cursor(true, flag);
            witness(flag);
        }
    }
}
