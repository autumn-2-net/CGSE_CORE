// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Finite primitive-state oracle, measured handoffs and independent closure replay. */
public final class ForwardContinuationTest {
    public static void main(String[] args) {
        long coldWork = replay(false);
        check(replay(true) == coldWork, "turns restarted already completed traversal or checking");
        check(word(false, false) == word(true, false), "word transfer repeated work");
        word(true, true);
        trace();
        for (boolean fuel : new boolean[]{false, true})
            check(successor(fuel, false) == successor(fuel, true), "parked edge repeated work");
        limits();
        checker();
        sparseCertificates();
        System.out.println("Forward continuation: exact primitive closure, partial successor/proof replay, measured handoffs, memory and cancellation passed");
    }

    private static List<GraphRecipe<String>> recipes() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (String group : List.of("A", "B")) for (int i = 0; i < 9; i++)
            recipes.add(recipe(group + i, Map.of("F", 1L, group + i, 1L), Map.of(group + (i + 1) % 9, 1L)));
        recipes.add(recipe("finish", Map.of("F", 1L, "A8", 1L, "B8", 1L), Map.of("G", 1L)));
        return recipes;
    }

    private static long replay(boolean sliced) {
        var budget = budget();
        var journal = new CountProof.Journal(16L << 20);
        budget.proofJournal(journal);
        var recipes = recipes();
        var stock = Map.of("F", 16L, "A0", 1L, "B0", 1L);
        var goal = Map.of("G", BigInteger.ONE);
        long spent;
        try (var model = RecipeCountModel.forShell(recipes, goal, stock, Set.of(), budget);
             var search = CountReachability.create(model)) {
            check(search != null, "ordinary small net refused");
            var queue = new AnytimeQueue(budget);
            queue.add(search);
            long before = budget.nodes();
            int handoffs = 0;
            while (true) {
                boolean done;
                if (sliced) {
                    try (var turn = queue.select().begin()) { done = search.step(); }
                } else done = search.step();
                if (done) break;
                handoffs++;
                check(search.result() == null && journal.executions().isEmpty(), "partial traversal published a proof");
            }
            check(handoffs > 1, "fixture did not exercise continuation");
            spent = budget.nodes() - before;
            check(search.result() == BackwardCoverability.Result.CLOSED, "finite closure was not completed");
            check(journal.executions().size() == 1, "expected one completed root certificate");
            var proof = journal.executions().get(0);
            check(proof.states().size() <= 117, "expanded finite state space: " + proof.states().size());
            check(rawClosure(proof), "independent raw-transition closure rejected the proof");
            check(ExecutionProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED, "serialized checker contract changed");
        }
        check(budget.reservedBytes() == 0, "retained frontier/checker leaked budget memory");
        return spent;
    }

    private static long word(boolean sliced, boolean cancel) {
        var budget = budget();
        var grow = recipe("grow", Map.of("A", 1L), Map.of("A", 2L));
        try (var model = RecipeCountModel.forShell(List.of(grow), Map.of("A", BigInteger.valueOf(33)),
                Map.of("A", 1L), Set.of(), budget)) {
            long fixed = budget.reservedBytes();
            try (var search = CountReachability.create(model)) {
                long initial = budget.reservedBytes();
                boolean detached = false;
                while (!(sliced ? CountFrontierChecks.visit(budget, 1, search::step) : search.step())) {
                    check(search.result() == null && search.witness() == null && search.counts() == null,
                            "partly counted word escaped");
                    if (budget.reservedBytes() < initial) {
                        detached = true;
                        check(budget.reservedBytes() > fixed, "lost ownership of the retained path");
                        if (cancel) {
                            budget.cancel();
                            try { search.step(); throw new AssertionError("word accounting ignored cancellation"); }
                            catch (CancellationException expected) { return 0; }
                        }
                    }
                }
                check(detached && !cancel, "missed traversal handoff");
                check(search.result() == BackwardCoverability.Result.WITNESS &&
                        search.counts()[0].equals(BigInteger.valueOf(32)), "lost count vector");
                var actual = SequenceSummary.of(search.witness(), Map.of("grow", grow));
                check(actual.required("A").equals(BigInteger.ONE) && actual.delta("A").equals(BigInteger.valueOf(32)),
                        "wrong detached word");
                check(budget.reservedBytes() > fixed && budget.reservedBytes() < initial, "wrong retained footprint");
            }
            check(budget.reservedBytes() == fixed, "incorrect word release");
        } finally {
            check(budget.reservedBytes() == 0, "detached word leaked");
        }
        return budget.searchTicks();
    }

    /** Only the goal check and tracing remain after inserting the last
     * marking. A one-unit grant cannot reconstruct the whole path. */
    private static void trace() {
        var budget = budget();
        var grow = recipe("grow", Map.of("A", 1L), Map.of("A", 2L));
        var action = new BackwardCoverability.Action<>(new PlanStep.Batch("grow", 1), SequenceSummary.recipe(grow));
        int edges = 32;
        try (var search = new ForwardCoverability<>(List.of(grow), List.of("A"), List.of(BigInteger.ONE),
                List.of(BigInteger.valueOf(edges + 1)), List.of(action), budget, false)) {
            long held = budget.reservedBytes();
            long after = budget.searchTicks();
            int visits = 0;
            while (!CountFrontierChecks.visit(budget, 1, search::step)) {
                check(search.witness() == null && search.result() == null, "partial traceback escaped");
                visits++;
                if (budget.reservedBytes() > held) {
                    held = budget.reservedBytes();
                    after = budget.searchTicks();
                    visits = 0;
                }
            }
            check(visits > 1 && budget.searchTicks() - after >= edges * PlanningBudget.WORK_SCALE,
                    "path assembly bypassed the owner or search budget");
            var program = search.takeWitness();
            try {
                check(program.program() instanceof PlanStep.Sequence seq && seq.children().size() == edges,
                        "incomplete traceback");
                try { search.takeWitness(); throw new AssertionError("double transfer"); }
                catch (IllegalStateException expected) { /* exactly one owner */ }
            } finally { budget.release(program.bytes()); }
        }
        check(budget.reservedBytes() == 0, "forward path leaked");
    }

    /** The fuel variant keeps a dominance group as well as the marking.
     * Neither comparison nor the effect may be applied again on wakeup. */
    private static long successor(boolean fuel, boolean block) {
        var budget = budget();
        var action = recipe("make", Map.of("A", 1L), fuel ? Map.of("B", 1L) : Map.of("A", 2L));
        var goal = Map.of(fuel ? "B" : "A", BigInteger.valueOf(fuel ? 3 : 6));
        try (var model = RecipeCountModel.forShell(List.of(action), goal, Map.of("A", 3L), Set.of(), budget);
             var search = CountReachability.create(model)) {
            if (block) {
                long held = budget.availableBytes();
                budget.reserve(held);
                long[] request = {0};
                try {
                    while (request[0] == 0)
                        check(!search.stepOrPark(bytes -> request[0] = bytes), "denied edge retired the frontier");
                    check(request[0] > 0 && request[0] <= held && search.result() == null,
                            "missing successor reservation");
                } finally { budget.release(held); }
            }
            CountFrontierChecks.finish(budget, 1, search::step);
            check(search.result() == BackwardCoverability.Result.WITNESS &&
                    search.counts()[0].equals(BigInteger.valueOf(3)), "lost suspended edge");
            var word = SequenceSummary.of(search.witness(), Map.of("make", action));
            check(word.required("A").equals(fuel ? BigInteger.valueOf(3) : BigInteger.ONE) &&
                    word.delta(fuel ? "B" : "A").equals(BigInteger.valueOf(3)), "wrong resumed word");
        }
        check(budget.reservedBytes() == 0, "suspended edge leaked");
        return budget.searchTicks();
    }

    private static void limits() {
        for (boolean cancel : new boolean[]{false, true}) {
            var budget = budget();
            try (var model = RecipeCountModel.forShell(recipes(), Map.of("G", BigInteger.ONE),
                    Map.of("F", 16L, "A0", 1L, "B0", 1L), Set.of(), budget);
                 var search = CountReachability.create(model)) {
                check(!search.step() && search.result() == null, "fixture lacks a live frontier");
                if (cancel) {
                    budget.cancel();
                    try { search.step(); throw new AssertionError("cancelled continuation ran"); }
                    catch (CancellationException expected) { /* shared order remains cancelled */ }
                } else {
                    long held = budget.availableBytes();
                    budget.reserve(held);
                    while (!search.step()) {}
                    check(search.result() == BackwardCoverability.Result.UNKNOWN,
                            "failed frontier insertion became a proof or resumable edge");
                    budget.release(held);
                }
            }
            check(budget.reservedBytes() == 0, "abandoned retained search leaked");
        }
        // The only witness lies beyond the old 4096-state cutoff.
        var budget = budget();
        var grow = List.of(recipe("grow", Map.of("A", 1L), Map.of("A", 2L)));
        try (var model = RecipeCountModel.forShell(grow, Map.of("A", BigInteger.valueOf(4200L)),
                     Map.of("A", 1L), Set.of(), budget);
             var search = CountReachability.create(model)) {
            while (!search.step()) {}
            check(search.result() == BackwardCoverability.Result.WITNESS &&
                    search.counts()[0].equals(BigInteger.valueOf(4199)), "funded frontier was discarded");
            var word = SequenceSummary.of(search.witness(), Map.of("grow", grow.get(0)));
            check(word.required("A").equals(BigInteger.ONE) && word.delta("A").equals(BigInteger.valueOf(4199)),
                    "long witness violates the original marking");
        }
        check(budget.reservedBytes() == 0, "long frontier leaked");
    }

    private static void checker() {
        var initial = List.of(BigInteger.ONE, BigInteger.ZERO, BigInteger.ZERO);
        var other = List.of(BigInteger.ZERO, BigInteger.ONE, BigInteger.ZERO);
        var goal = List.of(BigInteger.ZERO, BigInteger.ZERO, BigInteger.ONE);
        var inputs = List.of(initial, other);
        var outputs = List.of(other, initial);
        var proof = proof(initial, goal, inputs, outputs, List.of(initial, other));
        for (var value : List.of(proof,
                proof(initial, initial, inputs, outputs, proof.states()),
                proof(initial, goal, inputs, outputs, List.of(initial)),
                proof(initial, goal, inputs, outputs, List.of(other)),
                proof(initial, goal, inputs, List.of(goal, initial), proof.states()))) {
            var check = new ExecutionProof.Replay(value);
            int steps = 0;
            while (!check.step(1, unused -> {})) check(++steps < 1000, "one-unit proof grant stalled");
            check((check.result() == CountProof.Verdict.VERIFIED) == rawClosure(value), "incremental proof differs from raw replay");
        }
        var invalid = proof(initial, goal, inputs, List.of(List.of(BigInteger.valueOf(-1)), initial), proof.states());
        var check = new ExecutionProof.Replay(invalid);
        while (!check.step(3, unused -> {})) {}
        check(check.result() == CountProof.Verdict.INVALID, "malformed/negative vector accepted");
        check(ExecutionProof.verify(proof, 1) == CountProof.Verdict.INCOMPLETE, "incomplete replay became a proof");
        var unknownKind = new ExecutionProof.Certificate("test", null, initial, goal, inputs, outputs, List.of(), Set.of());
        check(ExecutionProof.verify(unknownKind, 1000) == CountProof.Verdict.INVALID, "missing certificate kind accepted");
        var budget = budget();
        check = new ExecutionProof.Replay(proof);
        check.step(7, budget::charge);
        budget.cancel();
        try { check.step(7, budget::charge); throw new AssertionError("checker ignored cancellation"); }
        catch (CancellationException expected) { /* cancellation reaches every bounded checker step */ }
    }

    private static void sparseCertificates() {
        // Beyond a machine word, with zero-input/read arcs, a large amount and
        // requirements at both ends. Compare the sparse checker with a dense
        // raw-arc oracle, including omitted successors and changed supply.
        int size = 130;
        BigInteger amount = BigInteger.ONE.shiftLeft(90);
        var a = new ArrayList<>(Collections.nCopies(size, BigInteger.ZERO));
        a.set(0, amount); a.set(64, BigInteger.ONE);
        var b = new ArrayList<>(a);
        b.set(64, BigInteger.ZERO); b.set(129, BigInteger.ONE);
        var goal = new ArrayList<>(Collections.nCopies(size, BigInteger.ZERO));
        goal.set(128, BigInteger.ONE);
        var read = new ArrayList<>(Collections.nCopies(size, BigInteger.ZERO));
        read.set(0, amount);
        var zero = Collections.nCopies(size, BigInteger.ZERO);
        var inputs = List.of(a, b, read, zero);
        var outputs = List.of(b, a, read, zero);
        var good = proof(a, goal, inputs, outputs, List.of(a, b));
        var changed = new ArrayList<List<BigInteger>>(outputs);
        var reachable = new ArrayList<>(a); reachable.set(128, BigInteger.ONE);
        changed.set(0, reachable);
        var negative = new ArrayList<>(zero); negative.set(127, BigInteger.ONE.negate());
        var badInputs = new ArrayList<List<BigInteger>>(inputs); badInputs.set(3, negative);
        for (var value : List.of(good, proof(a, goal, inputs, outputs, List.of(a)),
                proof(a, goal, inputs, changed, List.of(a, b)),
                proof(a, a, inputs, outputs, List.of(a, b)))) {
            var check = new ExecutionProof.Replay(value);
            int work = 0;
            while (!check.step(1, unused -> {})) check(++work < 20_000, "sparse proof stalled");
            check((check.result() == CountProof.Verdict.VERIFIED) == rawClosure(value), "sparse/dense proof mismatch");
        }
        check(ExecutionProof.verify(proof(a, goal, badInputs, outputs, List.of(a, b)), 20_000) ==
                CountProof.Verdict.INVALID, "negative zero-looking requirement escaped validation");
        var marked = new ExecutionProof.Certificate("test", ExecutionProof.Kind.FORWARD_BOUNDARY,
                a, goal, inputs, changed, List.of(a, b), Set.of(0));
        check(ExecutionProof.verify(marked, 20_000) == CountProof.Verdict.VERIFIED, "marked escape changed semantics");
    }

    /** Independent enumeration over raw certificate arcs; no solver/checker helpers. */
    private static boolean rawClosure(ExecutionProof.Certificate proof) {
        var states = new HashSet<>(proof.states());
        if (!states.contains(proof.initial())) return false;
        for (var state : states) {
            boolean goal = true;
            for (int k = 0; k < state.size(); k++) if (state.get(k).compareTo(proof.goal().get(k)) < 0) goal = false;
            if (goal) return false;
            for (int r = 0; r < proof.inputs().size(); r++) {
                boolean enabled = true;
                var next = new ArrayList<BigInteger>();
                for (int k = 0; k < state.size(); k++) {
                    if (state.get(k).compareTo(proof.inputs().get(r).get(k)) < 0) enabled = false;
                    next.add(state.get(k).subtract(proof.inputs().get(r).get(k)).add(proof.outputs().get(r).get(k)));
                }
                if (enabled && !states.contains(next)) {
                    if (proof.kind() != ExecutionProof.Kind.FORWARD_DOMINANCE) return false;
                    boolean covered = false;
                    for (var maximum : states) {
                        boolean leq = true;
                        for (int k = 0; k < next.size(); k++)
                            if (next.get(k).compareTo(maximum.get(k)) > 0) leq = false;
                        covered |= leq;
                    }
                    if (!covered) return false;
                }
            }
        }
        return true;
    }

    private static ExecutionProof.Certificate proof(List<BigInteger> initial, List<BigInteger> goal,
            List<List<BigInteger>> inputs, List<List<BigInteger>> outputs, List<List<BigInteger>> states) {
        return new ExecutionProof.Certificate("test", ExecutionProof.Kind.FORWARD_BOUNDARY, initial, goal, inputs, outputs, states, Set.of());
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }
    private static PlanningBudget budget() { return new PlanningBudget(0, 40_000_000, 256L << 20, () -> false, System::nanoTime); }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
