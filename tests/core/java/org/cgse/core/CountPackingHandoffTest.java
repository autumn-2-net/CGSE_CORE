// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;
import static org.cgse.core.CountViewCursor.Engine;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** The last price visit may be the only producer of a population seed. */
public final class CountPackingHandoffTest {
    private static final int N = 64;

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            recover(reverse, null, false);
            recover(reverse, null, true);
            recover(reverse, Engine.POPULATION.id, false);
            recover(reverse, "count_packing_genetic", false);
            requireSamplerInput(reverse);
        }
        System.out.println("Retired packing prices, refusal, cancellation and sampler admission passed");
    }

    private static CountModelViews open(PlanningBudget b, boolean reverse, boolean binary) {
        var lo = new BigInteger[N]; Arrays.fill(lo, ZERO);
        var hi = new BigInteger[N]; Arrays.fill(hi, binary ? ONE : TWO);
        var pos = new TreeMap<Integer, BigInteger>();
        var neg = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < N; i++) {
            pos.put(i, valueOf(binary ? 3 : 1));
            neg.put(i, valueOf(binary ? -5 : -1));
        }
        var cap = new Constraint(pos, valueOf(binary ? 8 : 64));
        var need = new Constraint(neg, valueOf(binary ? -10 : -32));
        return CountModelViews.create(reverse ? List.of(need, cap) : List.of(cap, need), lo, hi, b);
    }

    private static void recover(boolean reverse, String disabled, boolean cancel) {
        var off = new HashSet<String>();
        for (var e : Engine.values()) if (e != Engine.PACKING_CORE && e != Engine.POPULATION) off.add(e.id);
        if (disabled != null) off.add(disabled);
        var b = new PlanningBudget(0, 500_000, 1L << 20, () -> false, System::nanoTime).disableAlgorithms(off);
        b.enableAlgorithmMetrics();
        try (var model = open(b, reverse, false); var search = new CountViewSearch(model, b)) {
            model.compileLight();
            do {
                search.resume();
                CountFrontierChecks.visit(b, 1, search::step);
                check(search.retained(), "missing price service");
            } while (!b.algorithmMetrics().algorithms().containsKey(Engine.PACKING_CORE.id));
            long charged = b.reservedBytes(), held = b.availableBytes() - 1;
            b.reserve(held);
            try {
                CountFrontierChecks.finish(search, b, 1);
                check(search.counts() == null && !search.infeasible(), "temporary refusal concluded the view");
                check(b.reservedBytes() - held < charged, "kept the simplex tableau");
                long before = b.searchWork();
                check(!search.resumable() && search.advance() == TaskState.FINISHED &&
                        !search.resumable() && b.searchWork() == before, "spun while waiting for memory");
            } finally { b.release(held); }
            long priceTicks = b.algorithmMetrics().algorithms().get("count_packing_price").searchTicks();
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            check(!search.resumable(), "proposal entered proof mode");
            search.mode(CountPortfolioPolicy.Mode.FIRST_WITNESS);
            if (disabled != null) {
                check(!search.resumable() && !b.algorithmMetrics().algorithms().containsKey(Engine.POPULATION.id),
                        "disabled family or sole producer retained work");
            } else if (cancel) {
                b.cancel();
                try { search.advance(); throw new AssertionError("ignored cancellation"); }
                catch (CancellationException expected) {}
            } else {
                check(search.resumable(), "retired price owner lost the population");
                CountFrontierChecks.finish(search, b, 1);
                var x = search.counts();
                check(x != null && !search.infeasible() && x.length == N, "no resumed witness");
                check("count_packing_genetic".equals(search.candidateOrigin().algorithm()), "wrong producer");
                long sum = 0;
                for (var v : x) {
                    check(v.signum() >= 0 && v.compareTo(TWO) <= 0, "outside box");
                    sum += v.longValueExact();
                }
                check(32 <= sum && sum <= 64, "violated original rows");
                check(priceTicks == b.algorithmMetrics().algorithms().get("count_packing_price").searchTicks(),
                        "rebuilt the LP");
                search.feedback(search.candidateOrigin(), CountViewSearch.CandidateOutcome.REJECTED, 0);
                check(!search.resumable(), "delivered the seed twice");
            }
        }
        check(b.reservedBytes() == 0, "retained a retired seed or population");
    }

    private static void requireSamplerInput(boolean reverse) {
        var b = new PlanningBudget(0, 500_000, 1L << 20, () -> false, System::nanoTime)
                .disableAlgorithms(Set.of("count_packing_genetic", "count_packing_sample"));
        try (var model = open(b, reverse, true)) {
            var s = model.packingStructure(model.original());
            var lp = new CountPackingCore.Relaxation(s.matrix, s.rhs, s.profit, b);
            while (!lp.done) check(lp.step(), "price refused");
            int[] order = new int[N]; Arrays.setAll(order, i -> i);
            long prior, start = b.reservedBytes();
            try (var pool = CountPackingPopulation.create(s, lp, order, b)) {
                check(pool != null, "missing sampler");
                prior = b.reservedBytes() - start;
            }
            long held = b.availableBytes() - (prior - 1);
            b.reserve(held);
            try (var pool = CountPackingPopulation.create(s, lp, order, b)) {
                check(pool == null && b.reservedBytes() == held + start,
                        "admitted an empty group without its only producer's input");
            } finally { b.release(held); }
            try (var pool = CountPackingPopulation.create(s, lp, order, b)) {
                CountFrontierChecks.finish(b, 1, pool::step);
                check("count_packing_ordered".equals(pool.candidateOrigin()) && s.accepts(pool.counts()),
                        "sampler did not recover");
            }
        }
        check(b.reservedBytes() == 0, "sampler leaked");
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
}
