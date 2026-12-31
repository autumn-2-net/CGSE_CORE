// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

import org.cgse.core.CountViewCursor.Engine;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** A branch may start a parameter witness before its last upper bound is known. */
public final class CountParameterServiceTest {
    private static final String SERVICE = Engine.RATIO_PARAMETERS.id;
    private static final long MEMORY = 16L << 20;

    private static List<Constraint> rows() {
        return List.of(new Constraint(Map.of(0, TWO.negate(), 1, ONE), TWO.negate()),
                new Constraint(Map.of(0, ONE, 1, TWO.negate()), TWO.negate()));
    }

    public static void main(String[] args) {
        for (boolean reverse : new boolean[]{false, true}) {
            var rows = new ArrayList<>(rows());
            if (reverse) Collections.reverse(rows);
            run(rows, null, 512, false);
            run(rows, SERVICE, 4096, false);
            run(rows, CountAlgorithm.VIEWS.id, 4096, false);
            run(rows, null, 4096, true);
        }
        for (int n : new int[]{2, 3}) {
            long plain = propagate(n, null);
            if (propagate(n, SERVICE) != plain || propagate(n, CountAlgorithm.VIEWS.id) != plain)
                throw new AssertionError("disabled projection still charged the worklist");
            propagate(n, "enabled");
        }
    }

    private static Set<String> isolate(String disabled) {
        var off = new HashSet<>(Set.of("count_suffix", "count_reachability", "count_row_balance",
                "count_zero_half", "count_probing", "count_neighborhood", "count_congruence"));
        for (var kind : CountAlgorithm.values()) if (kind != CountAlgorithm.VIEWS) off.add(kind.id);
        for (var engine : Engine.values()) if (engine != Engine.RATIO_PARAMETERS) off.add(engine.id);
        for (var role : CountBranchRole.COMPANIONS) off.add(role.id);
        if (disabled != null) off.add(disabled);
        return off;
    }

    private static void run(List<Constraint> rows, String off, long limit, boolean cancel) {
        var active = new AtomicReference<PlanningBudget>();
        var b = new PlanningBudget(0, limit, limit, 0, MEMORY,
                () -> cancel && SERVICE.equals(active.get().currentAlgorithmName()), System::nanoTime);
        active.set(b);
        b.disableAlgorithms(isolate(off));
        b.enableAlgorithmMetrics();
        try {
            // Embedding introduces a finish recipe whose count has no
            // initial upper endpoint. The independent replay checks every
            // physical prefix against the primitive consumption arcs.
            var result = CountModelReplay.solve("main-counts", rows,
                    new BigInteger[]{ZERO, ZERO}, new BigInteger[]{valueOf(100), valueOf(100)}, b, limit);
            if (cancel || result.infeasible()) throw new AssertionError("cancelled or restricted proof");
            var instances = b.algorithmMetrics().instances().stream().filter(i -> SERVICE.equals(i.algorithm())).toList();
            var counts = result.counts();
            if (off != null) {
                if (!instances.isEmpty() || counts != null)
                    throw new AssertionError("disabled parameter search reached the scheduler");
                return;
            }
            if (counts == null || counts[0].multiply(TWO).subtract(counts[1]).compareTo(TWO) < 0 ||
                    counts[1].multiply(TWO).subtract(counts[0]).compareTo(TWO) < 0)
                throw new AssertionError("missing feasible counts");
            if (instances.size() != 1 || instances.get(0).id() == 0)
                throw new AssertionError("wrong ticket " + instances);
            var usage = instances.get(0).usage();
            if (usage.dispatches() < 1 || usage.searchTicks() <= 0 || usage.firstVerifiedSearchWork() < 0 ||
                    usage.events().getOrDefault(AlgorithmEvent.CANDIDATE, 0L) != 1 ||
                    usage.events().containsKey(AlgorithmEvent.PROOF))
                throw new AssertionError("wrong producer " + usage);
        } catch (CancellationException expected) {
            if (!cancel) throw expected;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("branch retained its projection");
        }
    }

    private static long propagate(int n, String mode) {
        var rows = new ArrayList<>(rows());
        for (int i = 0; i < 2; i++) rows.add(new Constraint(Map.of(i, ONE), valueOf(100)));
        var b = new PlanningBudget(0, 1024, MEMORY, () -> false, System::nanoTime);
        boolean enabled = "enabled".equals(mode);
        if (mode != null && !enabled) b.disableAlgorithms(Set.of(mode));
        var pending = new ArrayList<CountParameterSearch>();
        try (var bounds = new CountBounds(n, rows, b, rows.size())) {
            if (mode != null) bounds.enableCandidates(pending::add);
            while (!bounds.step()) {}
            if (bounds.blocked() || bounds.proposal() != null || !TWO.equals(bounds.lowerBounds()[0]) ||
                    !TWO.equals(bounds.lowerBounds()[1]) || pending.size() != (enabled ? 1 : 0))
                throw new AssertionError("hidden solve or lost propagation");
            long work = b.searchWork();
            if (enabled) {
                var task = pending.get(0);
                if (task.work() != 0) throw new AssertionError("ran before the first turn");
                // A later bound rules out this projection. It must be
                // checked before publishing a vector or pruning a branch.
                rows.add(new Constraint(Map.of(0, ONE), ZERO));
                while (!task.checkedStep(rows)) {}
                if (task.result() != null || task.work() == 0 || bounds.blocked())
                    throw new AssertionError("unverified parameter point");
            }
            return work;
        } finally {
            pending.forEach(CountParameterSearch::close);
            if (b.reservedBytes() != 0) throw new AssertionError("projection leaked");
        }
    }
}
