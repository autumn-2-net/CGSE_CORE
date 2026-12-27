// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Map;

public final class InventoryMergeBoundaryTest {
    public static void main(String[] args) {
        var extra = BigInteger.ONE.shiftLeft(63);
        var stock = PlanningInventory.exactSnapshot(Map.of("raw", 10L, "wide", extra));
        var debt = Map.of("raw", -1L);
        reject(Map.of("raw", 10L), debt, null);
        reject(stock, debt, null);
        reject(debt, stock, null);
        reject(stock, Map.of("target",-1L), "target");
        reject(Map.of("raw",10L,"x",Long.MAX_VALUE), Map.of("raw",-1L,"x",1L), null);
        var valid = PlanningInventory.availability(stock, Map.of("raw", 2L,"wide",1L));
        if (!PlanningInventory.exactAmounts(valid).equals(Map.of(
                "raw",BigInteger.valueOf(12), "wide",extra.add(BigInteger.ONE))))
            throw new AssertionError("wide balance changed");
    }
    private static void reject(Map<String,Long> stock, Map<String,Long> forecast, String excluded) {
        try {
            PlanningInventory.availability(stock, forecast, excluded);
            throw new AssertionError("invalid ownership " + stock + " / " + forecast);
        } catch (IllegalArgumentException expected) {
            // Each input must be non-negative even if the final amount is valid.
        }
    }
}
