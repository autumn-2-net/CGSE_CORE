// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.ORIGINAL_INFEASIBLE;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Repeated slot families must remain distinct when rule-specific startup credits differ. */
public final class CapturedPriceFoldingTest {
    private static final long WORK = 2_000_000, SPACE = 32L << 20;

    // Only A (key 1) has stock. Every slot normally needs at least two A
    // per scale unit. The cheaper variant saves exactly the missing A.
    private static Target request(int width, int slots, boolean cheaper, boolean enough) {
        var list = new ArrayList<Input<Integer>>();
        long needed = 1;
        for (int n = 0; n < slots; n++) {
            var choices = new ArrayList<Candidate<Integer>>();
            int scale = n % 9 + 1;
            for (int k = 1; k <= width; k++) {
                long amount = (k == 1 ? 2 : 1) * scale;
                if (cheaper && n == slots / 2 && k == 1) amount--;
                choices.add(new Candidate<>(new Amount<>(k, amount), null, false));
                if ((n + k) % 5 == 0) choices.add(choices.get(choices.size() - 1));
            }
            if ((n & 1) != 0) Collections.reverse(choices);
            list.add(new Input<>(1, choices, (n & 1) != 0 ? InputMode.INDIVISIBLE : InputMode.MIXED));
            needed += 2L * scale;
        }
        list.add(new Input<>(1, List.of(new Candidate<>(new Amount<>(1, 1), null, false)), InputMode.INDIVISIBLE));
        var rule = new Pattern("r", "r", list, List.of(new Amount<>(0, 1)), true, true);
        return new Target(new Snapshot(width + 1, List.of(rule), true),
                new Request(0, 1, Map.of(1, needed - (enough ? 0 : 1)), Set.of(), Map.of(), false, false), GraphMode.FULL);
    }

    // S spends one of A and B, returning K. The two rules share S, but
    // only y can supply K for the first x. Need size+2 raw items.
    private static Target returned(int size, boolean reverse, boolean enough) {
        var c = new Input<>(1, List.of(new Candidate<>(new Amount<>(1, 1), 3, false),
                new Candidate<>(new Amount<>(2, 1), 3, false)), InputMode.INDIVISIBLE);
        var k = new Input<>(1, List.of(new Candidate<>(new Amount<>(3, 2), null, false)), InputMode.INDIVISIBLE);
        var slots = new ArrayList<>(Collections.nCopies(size, c));
        slots.add(k);
        var x = new Pattern("x", "x", slots, List.of(new Amount<>(0, 1), new Amount<>(3, 2)), true, true);
        var y = new Pattern("y", "y", List.of(c), List.of(new Amount<>(4, 1)), true, true);
        return new Target(new Snapshot(5, reverse ? List.of(y, x) : List.of(x, y), true),
                new Request(0, 1, Map.of(1, size + (enough ? 2L : 1L)), Set.of(), Map.of(), false, false), GraphMode.FULL);
    }

    private static void check(boolean valid, Object message) {
        if (!valid) throw new AssertionError(message);
    }

    private static Certificate prove(Target order, long limit, long bytes) {
        var b = new PlanningBudget(0, limit, limit, 8192, bytes, () -> false, System::nanoTime);
        var task = new CapturedProofWork(order, b, WORK, SPACE);
        try (task) {
            var previous = task.latest();
            while (!task.step()) {
                var current = task.latest();
                if (current == previous) continue;
                check(current.evidence().claims().containsAll(previous.evidence().claims()), "lost a price");
                previous = current;
            }
        } catch (PlanningBudget.Exhausted stop) {
            check(stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT ||
                    stop.limit() == PlanningBudget.Limit.MEMORY_LIMIT, stop);
        }
        check(b.reservedBytes() == 0, "price workspace retained");
        Certificate p = task.latest();
        var replay = verifyAgainst(p, order, WORK, SPACE);
        check(replay.anchored() && replay.evidence() == VERIFIED &&
                replay.checked().equals(p.evidence().claims()), replay);
        return p;
    }

    private static Valuation stock(Target model, boolean activation) {
        var e = prove(model, WORK, SPACE).evidence();
        check(e.claims().contains(ORIGINAL_INFEASIBLE), "missing stock proof");
        check(!e.valuations().isEmpty(), "missing original-key price");
        Valuation price = e.valuations().get(0);
        if (activation) check(!price.activation().isEmpty(), "no startup charge");
        return price;
    }

    // The LP supplies an exact proposal. The next step still owes the
    // original inequalities before it can pay for any stock claim.
    private static void separate(boolean interrupt) {
        var target = returned(1, false, false);
        var b = new PlanningBudget(0, WORK, WORK, 0, SPACE, () -> false, () -> 0L)
                .disableAlgorithms(Set.of("capture.projection", "capture.envelope"));
        b.enableAlgorithmMetrics();
        var proof = new CapturedProofWork(target, b, WORK, SPACE);
        boolean proposed = false;
        try (proof) {
            while (!proof.step()) {
                var cost = b.algorithmMetrics().algorithms().get("capture.price_lp");
                if (proposed || cost == null || !cost.events().containsKey(AlgorithmEvent.CANDIDATE)) continue;
                proposed = true;
                check(proof.latest().evidence().claims().isEmpty() &&
                        cost.events().keySet().equals(Set.of(AlgorithmEvent.CANDIDATE)), cost);
                if (interrupt) {
                    proof.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT));
                    break;
                }
            }
        }
        check(proposed && b.reservedBytes() == 0, b.reservedBytes());
        var events = b.algorithmMetrics().algorithms().get("capture.price_lp").events();
        check(events.containsKey(AlgorithmEvent.CONSTRAINT) != interrupt &&
                events.containsKey(AlgorithmEvent.PROOF) != interrupt, events);
        var replay = verifyAgainst(proof.latest(), target, WORK, SPACE);
        check(replay.anchored() && replay.evidence() == VERIFIED &&
                replay.checked().equals(interrupt ? Set.of() : Set.of(ORIGINAL_INFEASIBLE)), replay);
    }

    public static void main(String[] args) {
        separate(true);
        separate(false);
        // All alternatives are stocked, so they cannot share a free
        // raw-material column. A unit of each B displaces exactly two A.
        var scaled = request(48, 64, false, false);
        var stocked = new LinkedHashMap<>(scaled.request().stock());
        for (int i = 2; i <= 48; i++) {
            long quantity = 1 + (i - 2) % 9;
            stocked.put(i, quantity);
            stocked.merge(1, -2 * quantity, Math::addExact);
        }
        stock(new Target(scaled.snapshot(), new Request(0, 1, stocked, Set.of(), Map.of(), false, false),
                GraphMode.FULL), false);
        var shortage = request(64, 64, false, false);
        Valuation p = stock(shortage, false);
        // The last unstocked alternative could be chosen everywhere.
        // Removing its lifted coordinate must invalidate the inequality.
        var prices = new HashMap<>(p.prices());
        check(prices.remove(64) != null, "price lost an original candidate");
        var changed = new Valuation(prices, p.gross(), p.activation());
        var proof = new Certificate(shortage.snapshot(), shortage.request(),
                new CapturedCatalog.Coverage(0, List.of(), false), null,
                new Evidence(GraphMode.FULL, null, Map.of(), Set.of(ORIGINAL_INFEASIBLE), List.of(changed)));
        var invalid = verifyAgainst(proof, shortage, WORK, SPACE);
        check(invalid.anchored() && invalid.evidence() == INVALID, invalid);
        for (var available : List.of(request(64, 64, true, false), request(64, 64, false, true)))
            check(prove(available, WORK, SPACE).evidence().claims().isEmpty(), "affordable original option");
        for (boolean reverse : List.of(false, true)) {
            stock(returned(85, reverse, false), true);
            check(prove(returned(85, reverse, true), WORK, SPACE).evidence().claims().isEmpty(), "x after y,y");
        }
        for (long limit : List.of(16_384L, 32_768L, 65_536L)) prove(shortage, limit, 2L << 20);
        check(!prove(shortage, WORK, 2L << 20).evidence().valuations().isEmpty(), "folded proof storage");
        prove(shortage, WORK, 256L << 10);
    }
}
