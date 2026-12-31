// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Separators for one fixed LP optimum. Each has its own ticket in the
 * owning branch, its own cursor and its own accounting. The immutable row
 * list, point and coordinate projection are shared until the first valid
 * cut invalidates that optimum. An empty round has no proof authority.
 */
final class CountSeparation implements AutoCloseable {
    interface Generator extends AutoCloseable {
        boolean step();
        List<ExactLinearProgram.Constraint> cuts();
        @Override void close();
    }

    static final List<CountAlgorithm> SERVICES = List.of(CountAlgorithm.COVER, CountAlgorithm.CLIQUES,
            CountAlgorithm.ROUNDING_CUTS, CountAlgorithm.GOMORY);

    private final EnumSet<CountAlgorithm> ready = EnumSet.noneOf(CountAlgorithm.class);
    private final EnumMap<CountAlgorithm, Generator> opened = new EnumMap<>(CountAlgorithm.class);
    private final List<ExactLinearProgram.Constraint> rows;
    private final ExactRational[] local;
    private final BigInteger[] lower, upper;
    private final ExactLinearProgram.Basis basis;
    private final PlanningBudget budget;
    private List<ExactLinearProgram.Constraint> cuts = List.of();

    final ExactRational[] point;
    final boolean afterRepair;

    CountSeparation(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                    ExactRational[] point, int[] projection, ExactLinearProgram.Basis basis,
                    boolean afterRepair, boolean structural, PlanningBudget budget) {
        this.rows = rows;
        this.lower = lower;
        this.upper = upper;
        this.point = point;
        this.basis = basis;
        this.afterRepair = afterRepair;
        this.budget = budget;
        local = projection == null ? point : Arrays.stream(projection).mapToObj(i -> point[i]).toArray(ExactRational[]::new);
        for (var engine : SERVICES) {
            if (!engine.enabled(budget)) continue;
            // Rank-one separation combines structural rows. Applying it
            // recursively to its own derived rows computes a different,
            // higher-rank closure and repeats the connected subset scan.
            if (!structural && engine == CountAlgorithm.ROUNDING_CUTS) continue;
            if (engine == CountAlgorithm.GOMORY ? basis != null : !afterRepair) ready.add(engine);
        }
    }

    private Generator open(CountAlgorithm engine) {
        return switch (engine) {
            case COVER -> new CountCoverCuts(rows, lower, upper, local, budget);
            case CLIQUES -> new CountCliques(rows, lower, upper, local, budget);
            case ROUNDING_CUTS -> new CountRoundingCuts(rows, lower, local, budget);
            case GOMORY -> new CountGomory(basis, local, budget);
            default -> throw new IllegalArgumentException("Not a separating service " + engine);
        };
    }

    boolean ready(CountAlgorithm engine) { return ready.contains(engine); }
    boolean done() { return ready.isEmpty(); }
    List<ExactLinearProgram.Constraint> cuts() { return cuts; }

    TaskState advance(CountAlgorithm engine) {
        if (!ready(engine)) throw new IllegalStateException("Inactive separator " + engine);
        var cursor = opened.computeIfAbsent(engine, this::open);
        if (!cursor.step()) return budget.yieldRequested() ? TaskState.YIELDED : TaskState.RUNNABLE;
        cuts = cursor.cuts();
        if (cuts.isEmpty()) ready.remove(engine);
        else {
            ready.clear();
            for (int i = 0; i < cuts.size(); i++) budget.algorithmEvent(AlgorithmEvent.CONSTRAINT);
        }
        opened.remove(engine);
        cursor.close();
        return TaskState.FINISHED;
    }

    @Override public void close() {
        for (var cursor : opened.values()) cursor.close();
        opened.clear();
        ready.clear();
    }
}
