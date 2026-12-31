// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.cgse.core.CapturedRecipe.*;

/** Startup verification must charge the same operations across worker handoffs. */
public final class CapturedStartupHandoffTest {
    private static final long ROOM = 4_000_000;

    private static PlanningBudget budget(long limit, BooleanSupplier cancelled) {
        return new PlanningBudget(0, limit, ROOM, 0, 64L << 20, cancelled, System::nanoTime);
    }

    private static CapturedCatalog.Entry<String> row(String id, String input, String output, int amount,
                                                      StateFamily<String> family) {
        var remaining = family == null ? null : family.nominalAfterOne(input);
        var value = new Candidate<>(new Amount<>(input, 1), remaining, false, false, family);
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(List.of(new Input<>(1, List.of(value))),
                List.of(new Amount<>(output, amount)), false, family != null));
    }

    private record Cost(long search, long compilation, String reason) {}

    private static Cost verify(int grant, long available, Wear rule, long limit, boolean cancel) {
        String root = rule == null ? "A" : "tool:32";
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        entries.add(row("make", root, "G", 1, rule));
        for (int i = 0; i < 32; i++) entries.add(row("grow" + i, rule == null ? "A" : "raw",
                rule == null || i == 0 ? root : "dust" + i, 2, null));
        var sources = new LinkedHashMap<String, List<Integer>>();
        for (int i = 0; i < entries.size(); i++) {
            var recipe = entries.get(i).recipe();
            for (var out : recipe.outputs()) sources.computeIfAbsent(out.what(), k -> new ArrayList<>()).add(i);
            for (var input : recipe.inputs()) for (var option : input.candidates()) if (option.remaining() != null)
                sources.computeIfAbsent(option.remaining(), k -> new ArrayList<>()).add(i);
        }
        var make = new GraphRecipe<>("make#0", "make", List.of(new GraphRecipe.Slot<>(root, 1)),
                rule == null ? Map.of("G", 1L) : Map.of("G", 1L, "tool:31", 1L));
        var word = new GraphPlan<>("G", 1, true, new PlanStep.Batch("make#0", 1), Map.of("make#0", make),
                Map.of(root, 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(word);
        // Interrupt at the final paid operation even when the child and
        // consumer finish in the very same scheduler visit.
        var current = new AtomicReference<PlanningBudget>();
        var account = budget(limit, () -> cancel && current.get().searchWork() >= limit - 1);
        current.set(account);
        var route = new AnytimeQueue.Route(new AnytimeQueue(account).add("startup"), null);
        try (var gate = new CapturedStartupVerification<>(entries, sources, word,
                Map.of(root, available), Set.of(), account, rule != null)) {
            while (true) {
                try (var turn = route.enter(grant * PlanningBudget.WORK_SCALE)) {
                    if (gate.step()) break;
                } catch (CancellationException stop) {
                    check(cancel && !gate.accepted(), "published after cancellation");
                    return null;
                } catch (PlanningBudget.Exhausted stop) {
                    check(!cancel && stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT && !gate.accepted(),
                            "accepted an unpaid guard");
                    return null;
                }
            }
            check(!cancel && gate.accepted() == (available > 1 || rule != null), gate.reason());
            return new Cost(account.searchWork(), account.compilationWork(), gate.reason());
        } finally {
            check(account.reservedBytes() == 0, "startup leaked");
        }
    }

    private static void compare(long available, Wear rule) {
        Cost whole = verify(4096, available, rule, ROOM, false);
        check(whole != null && whole.search > 0 && whole.compilation > 0, "missing startup charges");
        check(whole.equals(verify(1, available, rule, whole.search, false)), "split changed price or proof");
        check(verify(1, available, rule, whole.search - 1, false) == null, "unpaid final check");
        check(verify(1, available, rule, whole.search, true) == null, "published past cancellation");
    }

    private record Wear(String prefix, Set<String> terminals) implements StateFamily<String> {
        public String id() { return prefix; }
        public boolean accepts(String key) { return key.startsWith(prefix); }
        public long capacity(String key) { return Long.parseLong(key.substring(prefix.length())); }
        public String nominalAfterOne(String key) { return capacity(key) == 1 ? null : prefix + (capacity(key) - 1); }
        public Set<String> monotoneWearTerminals() { return terminals; }
    }

    private static void run(PlanningBudget b, int grant, BooleanSupplier task, boolean cancel) {
        var route = new AnytimeQueue.Route(new AnytimeQueue(b).add("wear"), null);
        int turns = 0;
        while (true) {
            long mark = b.threadTicks();
            if (cancel && ++turns == 5) b.cancel();
            boolean done;
            try (var turn = route.enter(grant * PlanningBudget.WORK_SCALE)) {
                done = task.getAsBoolean();
            }
            check(b.threadTicks() - mark <= grant * PlanningBudget.WORK_SCALE, "exceeded compilation slice");
            if (done) return;
        }
    }

    private enum Stop { NONE, CONTRACTS, GRAPH, ISOLATION, BOUNDARY }

    private static void mixedRoots(int width, boolean cancel) {
        var rules = new LinkedHashMap<StateFamily<String>, List<Candidate<String>>>();
        for (int i = 1; i < width; i++) rules.put(new Wear("extra" + i + ":", Set.of()), List.of());
        rules.put(new Wear("tool:", Set.of()), List.of());
        var use = new GraphRecipe<>("use", "use", List.of(new GraphRecipe.Slot<>("tool:32", 1),
                new GraphRecipe.Slot<>("A", 1)), Map.of("tool:31", 1L, "G", 1L));
        var before = new GraphRecipe<>("before", "before", List.of(new GraphRecipe.Slot<>("tool:33", 1)),
                Map.of("tool:32", 1L));
        var grow = new GraphRecipe<>("grow", "grow", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("A", 2L));
        var b = budget(ROOM, () -> false);
        var route = new AnytimeQueue.Route(new AnytimeQueue(b).add("roots"), null);
        try (var closure = new CapturedStateReturnClosure<>(rules, b);
             var guard = new SeedStartupGuard<>(List.of(use, before, grow), SequenceSummary.recipe(use),
                     Map.of("A", 1L, "tool:32", 1L), Map.of(), Set.of(), "G", 1, b)) {
            run(b, 1, closure::inspectContracts, false);
            run(b, 1, () -> closure.inspectIsolation(Set.of("A", "G")), false);
            check(closure.isolated(), "expected strictly isolated tool wear");
            guard.isolatedWear(closure);
            long start = b.compilationWork();
            while (true) {
                long mark = b.compilationWork();
                if (cancel && mark > start) b.cancel();
                boolean done;
                try (var turn = route.enter(PlanningBudget.WORK_SCALE)) { done = guard.step(); }
                check(b.compilationWork() - mark <= 1, "unsliced root check");
                if (done) break;
            }
            check(!cancel && b.compilationWork() - start >= width * 2L &&
                    guard.lost().equals(Map.of("A", 1L)), "lost a stalled root or rejected ordinary wear");
        } catch (CancellationException expected) {
            check(cancel, "unexpected cancellation");
        } finally {
            check(b.reservedBytes() == 0, "mixed roots leaked");
        }
    }

    private static long wear(int grant, Set<String> terminals, String input, Stop stop) {
        var account = budget(ROOM, () -> false);
        boolean declared = terminals != null;
        var family = new Wear("tool:", terminals);
        var sample = new Candidate<>(new Amount<>("tool:32", 1), "tool:31", false, false, family);
        var rules = new LinkedHashMap<StateFamily<String>, List<Candidate<String>>>();
        rules.put(family, List.of(sample));
        for (int i = 1; i < 64; i++) rules.put(new Wear("extra" + i + ":", terminals), List.of());
        try (var closure = new CapturedStateReturnClosure<>(rules, account)) {
            run(account, grant, closure::inspectContracts, stop == Stop.CONTRACTS);
            run(account, grant, closure::step, stop == Stop.GRAPH);
            check(closure.complete() && closure.monotone() == declared, "wrong return closure");
            run(account, grant, () -> closure.inspectIsolation(Set.of("raw")), stop == Stop.ISOLATION);
            check(closure.isolated() == declared, "wrong isolation");
            var rows = List.of(row("forge", input, "tool:32", 1, null));
            try (var boundary = new CapturedWearBoundary<>(rows, Map.of(), family, closure, account)) {
                run(account, grant, boundary::step, stop == Stop.BOUNDARY);
                check(boundary.certified() == input.equals("raw"), "missed feedback from " + input);
            }
            check(stop == Stop.NONE && account.searchWork() == 0, "missed stop or charged search");
            return account.compilationWork();
        } catch (CancellationException expected) {
            check(stop != Stop.NONE, "unexpected cancellation");
            return -1;
        } finally {
            check(account.reservedBytes() == 0, "state query leaked");
        }
    }

    public static void main(String[] args) {
        var dust = new LinkedHashSet<String>();
        for (int i = 0; i < 48; i++) dust.add("dust" + i);
        var terminals = Set.copyOf(dust);
        compare(1, null);
        compare(2, null);
        compare(1, new Wear("tool:", null));
        compare(1, new Wear("tool:", terminals));
        mixedRoots(1, false);
        mixedRoots(64, false);
        mixedRoots(64, true);
        for (String input : List.of("raw", "dust16", "extra63:17")) {
            long whole = wear(4096, terminals, input, Stop.NONE);
            check(whole == wear(1, terminals, input, Stop.NONE), "changed contract inspection price");
        }
        check(wear(4096, null, "raw", Stop.NONE) == wear(1, null, "raw", Stop.NONE), "changed graph price");
        for (Stop stop : List.of(Stop.CONTRACTS, Stop.GRAPH, Stop.ISOLATION, Stop.BOUNDARY))
            check(wear(1, stop == Stop.GRAPH ? null : terminals, "raw", stop) < 0, "missed " + stop);
        System.out.println("CapturedStartupHandoffTest: PASS");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
