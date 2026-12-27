// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Frozen proof vectors must keep source order, null rejection and malformed entries. */
public final class ProofEncounterOrderTest {
    private static void expect(Class<? extends RuntimeException> type, Runnable action) {
        try { action.run(); }
        catch (RuntimeException failure) {
            if (type.isInstance(failure)) return;
            throw failure;
        }
        throw new AssertionError("Expected " + type);
    }

    private static void check(Function<Map<Integer, BigInteger>, Map<Integer, BigInteger>> freeze) {
        expect(NullPointerException.class, () -> freeze.apply(null));
        for (int size : List.of(0, 1, 2)) {
            var values = new LinkedHashMap<Integer, BigInteger>();
            for (int i = 0; i < size; ++i) values.put(i, BigInteger.ONE);
            values.put(null, BigInteger.TEN);
            expect(NullPointerException.class, () -> freeze.apply(values));
            values.remove(null);
            values.put(42, null);
            expect(NullPointerException.class, () -> freeze.apply(values));
        }
        for (var keys : List.of(List.<Integer>of(), List.of(2), List.of(9, 1, 2), List.of(2, 1, 9))) {
            var source = new LinkedHashMap<Integer, BigInteger>();
            for (int key : keys) source.put(key, BigInteger.valueOf(key - 2L));
            var result = freeze.apply(source);
            source.clear();
            if (!new ArrayList<>(result.keySet()).equals(keys)) throw new AssertionError(result);
            for (int key : keys)
                if (!BigInteger.valueOf(key - 2L).equals(result.get(key))) throw new AssertionError(result);
            expect(UnsupportedOperationException.class, () -> result.put(42, BigInteger.ZERO));
            if (!keys.isEmpty())
                expect(UnsupportedOperationException.class, () -> result.entrySet().iterator().next().setValue(BigInteger.ZERO));
        }
    }

    public static void main(String[] args) {
        check(source -> new CapturedProof.Demand(0, source, BigInteger.ONE).amounts());
        check(source -> new CapturedProof.Evidence(GraphMode.FULL, null, source, Set.of(), List.of()).bill());
    }
}
