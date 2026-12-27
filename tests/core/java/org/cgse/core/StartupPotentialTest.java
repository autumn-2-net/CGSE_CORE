// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;

/** Only a strictly separated first batch may close the original stock lane. */
public final class StartupPotentialTest {
    private static final String T = "target", X = "source", R = "input", U = "other";
    private static final Map<String, Long> RATE = Map.of(R, 1L, X, 4L, U, 1L);
    private static final Map<String, Long> LESS = Map.of(R, 2L, X, 1L);

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static GraphRecipe<String> row(String id, String key, long units, Map<String, Long> output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, units)), output);
    }

    private static List<GraphRecipe<String>> inputs() {
        return List.of(row("launch", R, 7, Map.of(T, 4L)),
                row("direct", X, 1, Map.of(R, 4L)), row("split", X, 1, Map.of(U, 4L)),
                row("delayed", U, 1, Map.of(R, 1L)), row("restart", T, 1, Map.of(X, 2L, T, 1L)));
    }

    private static boolean replay(List<GraphRecipe<String>> rows, Map<String, Long> stock,
                                  Set<String> external, Map<String, Long> prices) {
        var budget = new PlanningBudget(0, 65536, () -> false);
        var proof = new StartupPotential.Replay<>(rows, new String(T), stock, external, prices, budget);
        while (!proof.step()) {}
        require(proof.step() && budget.reservedBytes() == 0);
        return proof.rejectedOriginal();
    }

    private static void tampering() {
        var rows = inputs();
        require(replay(rows, LESS, Set.of(), RATE));
        require(!replay(rows, Map.of(X, 1L, R, 3L), Set.of(), RATE));
        require(!replay(rows, Map.of(X, 1L, R, 2L, T, 1L), Set.of(), RATE));
        for (var key : List.of(T, U, X, R)) require(!replay(rows, LESS, Set.of(key), RATE));
        require(!replay(rows, LESS, Set.of(), Map.of(R, 1L, X, 4L)));
        require(!replay(rows, LESS, Set.of(), Map.of(R, 1L, U, 1L, X, 3L)));
        require(!replay(rows, LESS, Set.of(), Map.of(R, 1L, U, -1L, X, 4L)));
        require(!replay(rows, LESS, Set.of(), Map.of(U, Long.MAX_VALUE, R, 1L, X, 4L)));
        require(!replay(rows, PlanningInventory.exactSnapshot(Map.of(X, BigInteger.ONE.shiftLeft(81))),
                Set.of(), RATE));

        // An unindexed source, alternate goal or coproduct invalidates a proof
        // even if all indexed alternatives respect the proposed prices.
        for (var extra : List.of(row("extra", X, 1, Map.of(R, 5L)),
                row("joint", X, 1, Map.of(U, 3L, R, 2L)),
                row("alternate", R, 2, Map.of(T, 1L)),
                new GraphRecipe<>("config", "config",
                        List.of(new GraphRecipe.Slot<>(X, 1, 0, true)), Map.of(R, 1L)))) {
            var all = new ArrayList<>(rows);
            all.add(extra);
            require(!replay(all, LESS, Set.of(), RATE));
            var missing = new GraphCompiler<>(all, Map.of(T, List.of(rows.get(0)), X, List.of(rows.get(4)),
                    R, List.of(rows.get(1), rows.get(3)), U, List.of(rows.get(2))));
            require(!check(missing, LESS));
        }
    }

    private static boolean check(GraphCompiler<String> compiler, Map<String, Long> stock) {
        var budget = new PlanningBudget(0, 65536, () -> false);
        try (var trial = FirstProduction.begin(compiler, new String(T), stock, Set.of(), Set.of(), budget)) {
            require(trial != null);
            while (!trial.step()) {}
            return trial.blocked();
        } finally {
            require(budget.reservedBytes() == 0);
        }
    }

    private static void differentials() {
        // Enumerate every split of the initial X between the two routes.
        // No subsequent X can be used until T has actually been produced.
        var rows = new ArrayList<>(inputs());
        for (int order = 0; order < rows.size(); order++) {
            Collections.rotate(rows, 1);
            var compiler = new GraphCompiler<>(rows);
            for (long x = 0; x < 4; x++) for (long r = 0; r < 9; r++) for (long u = 0; u < 5; u++) {
                boolean reachable = false;
                for (long i = 0; i <= x; i++) {
                    long available = u + 4 * (x - i);
                    for (long k = 0; k <= available; k++) if (r + 4 * i + k >= 7) reachable = true;
                }
                require(check(compiler, Map.of(X, x, R, r, U, u)) != reachable);
            }
        }
    }

    private static long continuity(long limit, int memory, boolean cancel, boolean migrate) throws Exception {
        var catalog = new ArrayList<>(inputs());
        for (int i = 0; i < 100; i++) catalog.add(row("d" + i, "a", 1, Map.of("b", 2L)));
        var pool = new PlanningMemory(memory);
        var budget = new PlanningBudget(0, limit, () -> false).memory(pool);
        var other = migrate ? Executors.newSingleThreadExecutor() : null;
        try (var trial = FirstProduction.begin(new GraphCompiler<>(catalog), T, LESS, Set.of(), Set.of(), budget)) {
            if (trial == null) return 0;
            int calls = 0;
            try {
                while (!(other != null && calls % 2 == 1 ? other.submit(trial::step).get() : trial.step())) {
                    if (cancel && calls == 2) budget.cancel();
                    calls++;
                }
                if (memory >= 65536) require(trial.blocked());
                else require(!trial.blocked());
                return budget.nodes();
            } catch (PlanningBudget.Exhausted | CancellationException stop) {
                require(!trial.blocked());
                return -1;
            }
        } finally {
            if (other != null) other.shutdownNow();
            try { require(pool.used() == 0 && budget.reservedBytes() == 0); }
            finally { budget.closeMemory(); }
        }
    }

    public static void main(String[] args) throws Exception {
        tampering();
        differentials();
        long work = continuity(65536, 65536, false, false);
        require(work > 0 && work == continuity(65536, 65536, false, true));
        require(continuity(Math.max(1, work / 2), 65536, false, false) == -1);
        require(continuity(65536, 65536, true, false) == -1);
        continuity(65536, 1024, false, false);
    }
}
