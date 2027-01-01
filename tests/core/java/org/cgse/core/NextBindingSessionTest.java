// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CapturedRecipeDomainTest.check;

/** Request-level coverage. Never substitute a test allocator for the production session. */
public final class NextBindingSessionTest {
    private static final long WORK = 60_000_000, MEMORY = 128L << 20;
    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime);
    }

    private static Input<String> row(long count, String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k -> new Candidate<>(new Amount<>(k, count), null, false)).toList());
    }

    private static CapturedCatalog.Entry<String> recipe(String id, List<Input<String>> inputs, String... outputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                Arrays.stream(outputs).map(k -> new Amount<>(k, 1)).toList(), false, false));
    }

    private static CapturedCatalog.Result<String> solve(CapturedCatalog<String> catalog, GraphMode mode,
            Map<String, Long> stock, long n, boolean preview) {
        return solve(catalog, mode, stock, n, preview, false);
    }

    private static CapturedCatalog.Result<String> solve(CapturedCatalog<String> catalog, GraphMode mode,
            Map<String, Long> stock, long n, boolean preview, boolean shortage) {
        var b = budget();
        var work = catalog.begin("T", n, stock, false, true, b).graphMode(mode).conditionalPreviews(preview);
        try (work) {
            boolean done;
            do {
                done = work.step();
                long active = b.reservedBytes();
                check(active >= 0 && active <= b.peakBytes() && b.peakBytes() <= MEMORY, "invalid session accounting");
            } while (!done);
        }
        var result = work.result();
        var plan = result.plan();
        check(b.peakBytes() > 0 && b.reservedBytes() == 0, "unaccounted or leaked session");
        check(!result.coverage().complete(), b.diagnostics());
        boolean proven = shortage && mode == GraphMode.FULL;
        evidence(work, mode, proven, proven && preview);
        for (var domain : result.coverage().domains()) {
            if (domain.total().compareTo(BigInteger.ONE) > 0)
                check(domain.expanded().signum() == 0, "enumerated a prefix " + domain);
        }
        if (plan.status().executable()) {
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
        }
        if (plan.status().executable() || !plan.missingExact().isEmpty()) {
            var need = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", n, plan.seeds());
            check(need.equals(plan.initialExact()), "initial mismatch");
            check(!plan.missingExact().containsKey("T"), "borrowed target");
            need.forEach((key, value) -> check(value.subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L)))
                    .max(BigInteger.ZERO).equals(plan.missingExact().getOrDefault(key, BigInteger.ZERO)), "overdraw " + key));
        }
        return result;
    }

    private static void mixedStacks() {
        String[] keys = new String[64];
        for (int i = 0; i < keys.length; i++) keys[i] = "k" + i;
        var rows = new ArrayList<>(Collections.nCopies(8, row(2, keys)));
        rows.add(row(3, keys));
        var catalog = new CapturedCatalog<>(List.of(recipe("block#nested", rows, "T")));
        var stock = new java.util.LinkedHashMap<String, Long>();
        for (int i = 0; i < keys.length; i++) stock.put(keys[i], i < 2 ? 3L : i < 18 ? 2L : 1L);
        for (var mode : GraphMode.values()) {
            var two = solve(catalog, mode, stock, 2, true);
            check(two.plan().status().executable() && two.coverage().domains().get(0).additional().size() == 2,
                    "unexpected 64^9 support " + two.coverage());
            long runs = 1_000_000_000;
            var compressed = Map.of("k62", 16L * runs, "k63", 3L * runs);
            var large = solve(catalog, mode, compressed, runs, true);
            check(large.plan().status().executable() && large.plan().initial().equals(compressed) &&
                    large.plan().patternTimesExact().size() == 1 &&
                    large.plan().patternTimesExact().containsValue(BigInteger.valueOf(runs)), "uncompressed production");
        }
        check(catalog.producerIndexMetrics().hits() > 0, "warm route not tested");
    }

    private static void sharedPrices() {
        // Two deliveries use 2 + 3 each. Only y can serve both producers.
        // With 2x, 3y and 2z there are seven units. Adding two x and one
        // z suffices, so a valid three-unit bill meets the lower bound.
        for (int order = 0; order < 8; order++) {
            var light = (order & 1) == 0 ? row(2, "x", "y") : row(2, "y", "x");
            var heavy = (order & 2) == 0 ? row(3, "y", "z") : row(3, "z", "y");
            var up = recipe("up", List.of(heavy), "S");
            var down = recipe("down", List.of(row(1, "S"), light), "T");
            var catalog = new CapturedCatalog<>(order < 4 ? List.of(up, down) : List.of(down, up));
            for (var mode : GraphMode.values()) {
                var paid = solve(catalog, mode, Map.of("x", 2L, "y", 5L, "z", 3L), 2, true).plan();
                check(paid.status().executable(), "two producers failed " + order);
                var bill = solve(catalog, mode, Map.of("x", 2L, "y", 3L, "z", 2L), 2, true, true).plan();
                check(bill.status().conditionalPreview() == (mode == GraphMode.ACYCLIC) && !bill.missingExact().containsKey("S") &&
                        bill.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add)
                                .equals(BigInteger.valueOf(3)), "shared three-unit bill " + bill.missingExact());
            }
        }
    }

    private static void projectedSlots() {
        // Every slot's first alternative consumes a coproduct of this same
        // firing. Exclude all of them before entering the joint count search.
        var source = recipe("co", Collections.nCopies(66, row(1, "U", "raw")), "T", "U");
        var catalog = new CapturedCatalog<>(List.of(source));
        var paid = solve(catalog, GraphMode.ACYCLIC, Map.of("raw", 66L, "U", 66L), 1, false);
        check(paid.plan().status().executable() && paid.plan().initial().equals(Map.of("raw", 66L)) &&
                paid.coverage().domains().get(0).additional().equals(List.of(BigInteger.TWO.pow(66).subtract(BigInteger.ONE))),
                "lost physical coproduct exclusion or original ordinal");
    }

    private static void reorder() {
        for (int i = 0; i < 8; i++) {
            var ab = (i & 1) == 0 ? row(1, "A", "B") : row(1, "B", "A");
            var cd = (i & 2) == 0 ? row(1, "C", "D") : row(1, "D", "C");
            var p = recipe("P", List.of(ab, cd), "T", "U");
            var q = recipe("Q", List.of(row(1, "U")), "B", "C");
            var catalog = new CapturedCatalog<>(i < 4 ? List.of(p, q) : List.of(q, p));
            var stock = Map.of("A", 1L, "D", 1L);
            var full = solve(catalog, GraphMode.FULL, stock, 2, true).plan();
            check(full.status().executable() && full.initial().equals(stock) && full.patternTimesExact().size() == 3,
                    "missed AD -> Q -> BC " + i);
            var dag = solve(catalog, GraphMode.ACYCLIC, stock, 2, false).plan();
            check(!dag.status().executable() && dag.missingExact().isEmpty(), "cyclic production leaked into DAG");
            var acyclic = Map.of("A", 2L, "D", 2L);
            var direct = solve(catalog, GraphMode.ACYCLIC, acyclic, 2, false).plan();
            check(direct.status().executable() && direct.initial().equals(acyclic) &&
                    direct.patternTimesExact().size() == 1, "discarded legal acyclic route " + i);
        }
    }

    private static void switchStock() {
        var p = recipe("root", List.of(row(1, "a{0}", "a{1}", "a{2}")), "T");
        var q = recipe("producer", List.of(row(1, "b{0}", "b{1}")), "a{2}");
        var catalog = new CapturedCatalog<>(List.of(q, p));
        for (var mode : GraphMode.values()) {
            for (String key : List.of("a{0}", "b{1}", "a{1}", "b{0}")) {
                var stock = Map.of(key, 1L);
                var plan = solve(catalog, mode, stock, 1, false).plan();
                check(plan.status().executable() && plan.initial().equals(stock), "stale binding " + key);
            }
            var unpaid = solve(catalog, mode, Map.of(), 1, false, true).plan();
            check(!unpaid.status().executable() && unpaid.missingExact().isEmpty(), "silent loan");
            var preview = solve(catalog, mode, Map.of(), 1, true, true).plan();
            check(preview.status().conditionalPreview() == (mode == GraphMode.ACYCLIC) && preview.missingExact().size() == 1 &&
                    !preview.missingExact().containsKey("a{2}"), "borrowed intermediate");
        }
    }

    private static void interrupt() {
        var catalog = new CapturedCatalog<>(List.of(recipe("P", List.of(row(1, "a", "b")), "T")));
        for (int interrupt = 0; interrupt < 3; interrupt++) {
            var b = budget();
            b.enableMetrics();
            try (var work = catalog.begin("T", 1, Map.of("b", 1L), false, true, b)) {
                // Interrupt a concrete proposal in flight, then interrupt
                // between publication of a checked word and final delivery.
                if (interrupt == 0) {
                    while (b.candidates().origins().values().stream().noneMatch(c -> c.proposed() > 0))
                        check(!work.step(), "no proposal");
                    check(work.latest().plan() == null && b.candidates().firstVerifiedSearchWork() < 0,
                            "expected an unverified proposal");
                } else {
                    while (work.latest().plan() == null) check(!work.step(), "no early publication");
                    check(work.latest().plan().status().executable() && work.latest().receipt() != null, "unchecked word");
                }
                if (interrupt == 2) {
                    b.cancel();
                    CapturedRecipeDomainTest.expect(CancellationException.class, work::step);
                } else {
                    var handoff = work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT));
                    if (interrupt == 0) check(handoff.plan().status().stop() == PlanningStatus.Stop.MEMORY_LIMIT &&
                            handoff.plan().recipes().isEmpty(), "unverified publication");
                    else {
                        check(handoff.plan().status().executable() && handoff.plan().initial().equals(Map.of("b", 1L)) &&
                                handoff.coverage().domains().get(0).additional().equals(List.of(BigInteger.ONE)), "lost ordinal");
                        evidence(work, GraphMode.FULL, false, false);
                    }
                }
            }
            check(b.reservedBytes() == 0, "interrupted trial leak");
        }
    }

    // Replay uses its own limits, including after the session closes. A verified
    // sparse coverage record says which bindings were used, not that they exhaust the order.
    static CapturedProof.Replay replay(CapturedCatalog<String>.Work work, GraphMode mode) {
        var b = work.ownerBudget();
        long search = b.searchWork(), compilation = b.compilationWork(), reserved = b.reservedBytes();
        var plan = work.result().plan();
        var subject = work.proofTarget(WORK, MEMORY);
        var archive = work.certificate(WORK, MEMORY);
        var replay = CapturedProof.verifyAgainst(archive, subject, WORK, MEMORY);
        var valid = CountProof.Verdict.VERIFIED;
        var absent = CountProof.Verdict.INCOMPLETE;
        var evidence = archive.evidence();
        boolean bill = !plan.missingExact().isEmpty();
        check(replay.anchored() && replay.coverage() == valid && archive.coverage().equals(work.result().coverage())
                        && replay.evidence() == valid && evidence.mode() == mode
                        && replay.checked().equals(evidence.claims()), "unverified capture " + replay);
        check(replay.witnessPresent() == plan.status().executable() && replay.execution() == (plan.status().executable() ? valid : absent)
                        && replay.conditional() == (bill ? valid : absent)
                        && evidence.bill().values().stream().sorted().toList()
                                .equals(plan.missingExact().values().stream().sorted().toList()),
                "execution or refill mismatch " + replay + " " + plan.missingExact());
        check(mode == GraphMode.FULL || replay.checked().isEmpty(), "restricted proof " + replay);
        check(search == b.searchWork() && compilation == b.compilationWork() && reserved == b.reservedBytes(),
                "export or replay charged the original order");
        return replay;
    }

    static void evidence(CapturedCatalog<String>.Work work, GraphMode mode, boolean proven, boolean pareto) {
        var plan = work.result().plan();
        var claims = replay(work, mode).checked();
        String detail = mode + " " + plan.status() + " " + plan.missingExact() + " " + claims;
        check(work.originalProofComplete() == proven && work.latest().status().originalInfeasible() == proven &&
                claims.contains(ORIGINAL_INFEASIBLE) == proven, "wrong full-stock conclusion " + detail);
        if (!plan.missingExact().isEmpty()) {
            check(!plan.status().executable() && plan.status().conditionalPreview() != proven && plan.status().originalInfeasible() == (proven), detail);
            if (proven && plan.missingExact().size() == 1)
                check(claims.contains(REFILL_TYPES), "missing one-key lower bound " + detail);
        } else {
            check((plan.status().proof() == PlanningStatus.Proof.INFEASIBLE) == proven, detail);
        }
        boolean types = claims.contains(REFILL_TYPES), quantities = claims.contains(REFILL_PARETO);
        var optimum = plan.refillOptimality();
        check((optimum != null) == (types || quantities) && (!pareto || quantities) &&
                        (optimum == null || optimum.cardinalityProven() == types &&
                                optimum.quantitiesParetoProven() == quantities), "wrong refill conclusion " + detail);
    }

    public static void main(String[] args) {
        mixedStacks();
        sharedPrices();
        projectedSlots();
        reorder();
        switchStock();
        interrupt();
        System.out.println("Sparse session, independent replay, hot capture, pairing and handoff passed");
    }
}
