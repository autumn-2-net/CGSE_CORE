// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import static org.cgse.core.CapturedRecipe.*;

/** Defensive misuse check. Reconfiguration is documented as pre-submission only. */
public final class ClosedCatalogRelayTest {
    enum Stage { LIVE, CLOSED, FINISHED }
    static void check(boolean b, String text) { if (!b) throw new AssertionError(text); }
    static Input<String> slot(String... keys) {
        return new Input<>(1, Arrays.stream(keys)
                .map(k -> new Candidate<>(new Amount<>(k, 1), null, false)).toList(), InputMode.INDIVISIBLE);
    }
    static CapturedCatalog.Entry<String> row(String name, List<Input<String>> ports, String output) {
        return new CapturedCatalog.Entry<>(name, "binding-" + name,
                new CapturedRecipe<>(ports, List.of(new Amount<>(output, 1)), false, false));
    }
    static CapturedCatalog<String> domain(String material) {
        return new CapturedCatalog<>(List.of(
                row("make", List.of(slot(material), slot("bad", "spare")), "P"),
                row("finish", List.of(slot("P")), "G")));
    }
    public static void main(String[] args) throws Exception {
        for (String config : List.of(
                "ACYCLIC CLOSED",
                "ACYCLIC LIVE",
                "ACYCLIC FINISHED",
                "FULL CLOSED")) {
            attempt(config.split(" "));
        }
    }

    private static void attempt(String[] args) {
        var mode = GraphMode.valueOf(args[0]);
        var stage = Stage.valueOf(args[1]);
        var b = new PlanningBudget(0, 1_000_000, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var stock = Map.of("raw", 1L, "spare", 1L);
        var request = new RequestPlanningWork<>(null, domain("raw"), "G", 1, stock,
                Set.of(), null, false, false, "DEFAULT", CatalystPolicy.MINIMAL,
                false, false, b, () -> false, ignored -> { throw new AssertionError("unexpected fallback"); })
                .graphMode(mode);
        String key = mode + " " + stage;
        try {
            int n = 0;
            while (!request.advance(null)) {
                check(++n < 100_000, "no receipt");
                if (stage != Stage.FINISHED && request.latest().plan() != null) break;
            }
            var paid = request.latest();
            check(paid.plan() != null && paid.plan().status().executable(), "no old order receipt");
            check(paid.plan().initial().getOrDefault("raw", 0L) == 1, "unexpected original binding");
            check((request.result() != null) == (stage == Stage.FINISHED), "wrong timing");
            PlanVerifier.verifyRuntimeInventory(paid.plan());
            if (stage != Stage.LIVE) request.close();
            var other = domain("unavailable");
            try {
                request.capturedCatalog(other);
            } catch (IllegalStateException rejected) {
                System.out.println(key + " rejected late catalog, revision=" + paid.revision());
                return;
            }
            throw new AssertionError("Rebound captured domain " + key);
        } finally {
            request.close();
            check(b.reservedBytes() == 0, "residual " + b.reservedBytes());
        }
    }
}
