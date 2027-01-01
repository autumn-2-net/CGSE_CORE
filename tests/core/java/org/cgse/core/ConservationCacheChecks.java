// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Direct drivers for the compiler's cooperative reader and copy lease. */
final class ConservationCacheChecks {
    private ConservationCacheChecks() {}

    static List<ConservationRay> sparse(List<BigInteger[]> rows) {
        var result = new ArrayList<ConservationRay>();
        for (var row : rows) {
            int n = 0;
            for (var x : row) if (x.signum() != 0) n++;
            var builder = new ConservationRay.Builder(row.length, n);
            for (int i = 0; i < row.length; i++) if (row[i].signum() != 0) builder.append(i, row[i]);
            result.add(builder.finish());
        }
        return result;
    }

    static <K> ConservationKernel<K> read(GraphCompiler<K> compiler, K key) {
        var b = new PlanningBudget(0, 1, 1, () -> false, System::nanoTime);
        try (var lookup = compiler.conservation.lookup(key, Set.of(), b)) {
            while (!lookup.step()) {}
            if (b.nodes() != 0 || b.cacheAccessWork() == 0) throw new AssertionError("lookup accounting");
            return lookup.overlap() ? null : lookup.basis();
        }
    }

    static <K> ConservationKernel.Capture<K> copy(GraphCompiler<K> compiler, K key, List<K> keys,
                                                 List<BigInteger[]> rows, PlanningBudget budget) {
        try (var lookup = compiler.conservation.lookup(key, Set.of(), budget)) {
            while (!lookup.step()) {}
            return lookup.retain(keys, sparse(rows));
        }
    }
}
