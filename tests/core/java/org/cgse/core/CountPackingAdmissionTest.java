// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Equal costs across row permutations. Resource refusal cannot close a view. */
public final class CountPackingAdmissionTest {
    private static final int N = 64;

    private static CountModelViews open(PlanningBudget b, boolean reverse) {
        var low = new BigInteger[N]; Arrays.fill(low, ZERO);
        var high = new BigInteger[N]; Arrays.fill(high, ONE);
        var pos = new TreeMap<Integer, BigInteger>();
        var neg = new TreeMap<Integer, BigInteger>();
        for (int j = 0; j < N; j++) { pos.put(j, ONE); neg.put(j, ONE.negate()); }
        var cap = new Constraint(pos, valueOf(40));
        var demand = new Constraint(neg, valueOf(-32));
        return CountModelViews.create(reverse ? List.of(demand, cap) : List.of(cap, demand), low, high, b);
    }

    private static void verify(BigInteger[] x) {
        check(x != null && x.length == N, "Lost witness");
        int used = 0;
        for (var value : x) {
            check(ZERO.equals(value) || ONE.equals(value), "Not binary");
            used += value.intValue();
        }
        check(32 <= used && used <= 40, "Violated original rows");
    }

    private static void measured(boolean reverse) {
        var b = new PlanningBudget(0, 524288, 1L << 20, () -> false, System::nanoTime);
        try (var owner = open(b, reverse)) {
            var view = owner.original();
            var offer = owner.packingOffer(view);
            long original = b.reservedBytes(), before = b.searchWork();
            long held = b.availableBytes() - 1;
            check(b.tryReserve(held) && b.searchWork() == before, "Reservation charged work");
            check(owner.packingStructure(view) == null, "Partial setup retained");
            long retry = offer.retryBytes();
            check(retry > b.availableBytes() && b.reservedBytes() == original + held, "Wrong recovery watermark");
            b.release(retry - 2); held -= retry - 2;
            before = b.searchWork();
            check(owner.packingStructure(view) == null && before == b.searchWork(), "Repeated rejected scan");
            b.release(held);

            var queue = new AnytimeQueue(b);
            queue.add("pack");
            CountPackingStructure s;
            int visits = 0;
            do {
                try (var turn = queue.select().begin()) { s = owner.packingStructure(view); }
                visits++;
            } while (offer.preparing());
            check(s != null && visits > 1, "Refusal poisoned the cache or suppressed yielding");
            held = b.availableBytes() - 1;
            b.reserve(held);
            check(offer.start(b, 1) == null && offer.retryBytes() > b.availableBytes(), "Unavailable core started");
            before = b.searchWork();
            check(owner.packingStructure(view) == s && offer.start(b, 1) == null &&
                    before == b.searchWork(), "Rebuilt the descriptor under pressure");
            b.release(held);
            try (var core = offer.start(b, 1)) {
                check(core != null, "Released workspace was not reused");
                while (true) {
                    while (!core.step()) {}
                    if (!core.paused()) break;
                    before = b.searchWork();
                    check(core.step() && before == b.searchWork(), "Polling charged work");
                    core.resume(1);
                }
                verify(owner.restoreAndCheck(view, core.counts()));
            }
        }
        check(b.reservedBytes() == 0, "Leaked ownership");
    }

    private static void delayed(boolean reverse) {
        var b = new PlanningBudget(0, 524288, 1L << 20, () -> false, System::nanoTime);
        try (var owner = open(b, reverse); var search = new CountViewSearch(owner, b)) {
            owner.compileLight();
            long held = b.availableBytes() - 1;
            check(b.tryReserve(held), "Failed to create pressure");
            CountFrontierChecks.finish(search, b, 4096);
            check(!search.infeasible() && search.counts() == null && !search.resumable(),
                    "Refusal became a proof or busy loop");
            long work = b.searchWork();
            b.release(held);
            check(search.resumable() && work == b.searchWork(), "Missed a released workspace");
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            check(!search.resumable(), "A candidate arm cannot prove infeasibility");
            search.mode(CountPortfolioPolicy.Mode.FIRST_WITNESS);
            check(search.resumable(), "Lost wakeup across mode change");
            CountFrontierChecks.finish(search, b, 4096);
            check(!search.infeasible(), "Recovered a false proof");
            verify(search.counts());
        }
        check(b.reservedBytes() == 0, "Recovery leaked memory");
    }

    private static void check(boolean yes, String message) {
        if (!yes) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        measured(false);
        measured(true);
        delayed(false);
        delayed(true);
        System.out.println("Packing offers, pressure release, actual charges, interruption and recovery passed");
    }
}
