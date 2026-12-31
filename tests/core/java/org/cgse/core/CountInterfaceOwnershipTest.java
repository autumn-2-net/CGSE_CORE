// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Exactly one tuple services a pending projection shared by multiple assignments. */
public final class CountInterfaceOwnershipTest {
    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            sharing(reverse, false, false);
            sharing(reverse, true, false);
            sharing(reverse, false, true);
        }
        for (String disabled : List.of("count_interface", "count_interface_assign", "count_interface_tuple"))
            table(disabled);
        for (boolean feasible : List.of(false, true)) {
            projected(feasible, Set.of("count_conditional_lcg"));
            projected(feasible, Set.of("count_conditional_affine"));
            projected(feasible, Set.of("count_conditional_lcg", "count_conditional_affine"));
        }
    }

    private static PlanningBudget budget(Set<String> off, AtomicBoolean stop) {
        var b = new PlanningBudget(0, 100_000, 16L << 20, stop::get, System::nanoTime).disableAlgorithms(off);
        b.enableAlgorithmMetrics();
        return b;
    }

    private static void sharing(boolean reverse, boolean feasible, boolean cancel) {
        // Splitting the star center leaves exactly the same 9-cycle for both
        // values. Its maximum independent set has size 4. For demand 5 both
        // tuples must reject on this first block before exploring any leaf.
        int cycle = 9, size = 3 * cycle + 2;
        var rows = new ArrayList<Constraint>();
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < cycle; i++) {
            terms.put(i, ONE.negate());
            rows.add(new Constraint(Map.of(i, ONE, (i + 1) % cycle, ONE), ONE));
        }
        rows.add(new Constraint(terms, valueOf(feasible ? -4 : -5)));
        for (int i = cycle + 1; i < size; i++) rows.add(new Constraint(Map.of(cycle, ONE, i, ONE), ONE));
        if (reverse) Collections.reverse(rows);
        var lo = new BigInteger[size];
        var hi = new BigInteger[size];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var stop = new AtomicBoolean();
        var b = budget(Set.of(), stop);
        try (var search = new CountInterfaceSearch(rows, lo, hi, b)) {
            while (!search.step()) {
                if (cancel && tuples(b).stream().filter(x -> x.dispatches() != 0).count() == 2) stop.set(true);
            }
            if (cancel || search.infeasible() == feasible || (search.counts() != null) != feasible)
                throw new AssertionError("Lost interface conclusion");
            if (feasible) {
                var point = search.counts();
                for (var x : point) if (x.signum() < 0 || x.compareTo(ONE) > 0)
                    throw new AssertionError("Outside binary box");
                for (var row : rows) {
                    var sum = ZERO;
                    for (var e : row.terms().entrySet()) sum = sum.add(e.getValue().multiply(point[e.getKey()]));
                    if (sum.compareTo(row.upper()) > 0) throw new AssertionError("Invalid tuple composition");
                }
            } else {
                var usage = tuples(b);
                if (usage.size() != 2 || usage.stream().filter(x -> x.relayTicks() > 0).count() != 1)
                    throw new AssertionError("One projected trail charged to several owners " + usage);
                var subscriber = usage.stream().filter(x -> x.relayTicks() == 0).findFirst().orElseThrow();
                if (subscriber.searchTicks() != 0 || subscriber.auxiliaryTicks() == 0)
                    throw new AssertionError("Subscription charged as a second projection " + subscriber);
            }
        } catch (CancellationException expected) {
            if (!cancel || !stop.get()) throw expected;
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked shared block");
    }

    private static List<AlgorithmMetrics.Usage> tuples(PlanningBudget b) {
        return b.algorithmMetrics().instances().stream().filter(x -> x.algorithm().equals("count_interface_tuple"))
                .map(AlgorithmMetrics.Instance::usage).toList();
    }

    private static void table(String disabled) {
        var rows = new ArrayList<Constraint>();
        for (int i = 1; i <= 2; i++) pair(rows, 0, i, -1, 2, 101);
        var low = new BigInteger[]{ZERO, ZERO, ZERO};
        var high = new BigInteger[]{ONE, valueOf(80), valueOf(80)};
        var b = budget(Set.of(disabled), new AtomicBoolean());
        try (var search = new CountSeparator(rows, low, high, b)) {
            CountFrontierChecks.finish(b, 1, search::step);
            if (search.infeasible() || !Arrays.equals(search.counts(), new BigInteger[]{ONE, valueOf(51), valueOf(51)}) ||
                    !b.algorithmMetrics().algorithms().containsKey("count_separator_table") || !tuples(b).isEmpty())
                throw new AssertionError("A disabled cutset displaced bucket elimination " + disabled);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked table");
    }

    private static void projected(boolean feasible, Set<String> disabled) {
        // Each independent block has 3x+y=5, x+2y=5 (or 4). The first
        // system fixes (1,2), the second would require x=6/5.
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i <= 2; i += 2) {
            pair(rows, i, i + 1, 3, 1, 5);
            pair(rows, i, i + 1, 1, 2, feasible ? 5 : 4);
        }
        var off = new HashSet<>(disabled);
        off.add("count_separator_table");
        var b = budget(off, new AtomicBoolean());
        try (var search = new CountSeparator(rows, new BigInteger[]{ZERO, ZERO, ZERO, ZERO},
                new BigInteger[]{TWO, TWO, TWO, TWO}, b)) {
            CountFrontierChecks.finish(b, 1, search::step);
            boolean proof = !feasible && !off.contains("count_conditional_lcg");
            var expected = feasible && disabled.size() == 1 ? new BigInteger[]{ONE, TWO, ONE, TWO} : null;
            var services = b.algorithmMetrics().algorithms();
            if (search.infeasible() != proof || !Arrays.equals(expected, search.counts()) ||
                    !Collections.disjoint(off, services.keySet()) ||
                    (disabled.size() == 1) != services.containsKey("count_interface"))
                throw new AssertionError("Wrong cutset service or scope " + off + " " + services.keySet());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked projected domain");
    }

    private static void pair(List<Constraint> rows, int i, int j, int a, int b, int rhs) {
        rows.add(new Constraint(Map.of(i, valueOf(a), j, valueOf(b)), valueOf(rhs)));
        rows.add(new Constraint(Map.of(i, valueOf(-a), j, valueOf(-b)), valueOf(-rhs)));
    }
}
