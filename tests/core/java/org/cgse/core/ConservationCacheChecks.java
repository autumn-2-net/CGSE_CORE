// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Direct drivers for the compiler's cooperative reader and copy lease. */
final class ConservationCacheChecks {
    private ConservationCacheChecks() {}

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
            return lookup.retain(keys, rows);
        }
    }
}
