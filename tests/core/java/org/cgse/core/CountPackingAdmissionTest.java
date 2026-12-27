// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;
import static org.cgse.core.CountPackingAdmission.State.*;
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
            var cost = CountPackingAdmission.cold(view);
            long row = 48 + 8 * N;
            long held = b.availableBytes() - cost.bytes() - row;
            check(b.tryReserve(held) && b.searchWork() == before, "Quote was charged");
            check(owner.packingStructure(view) == null, "Partial setup retained");
            var refusal = offer.report(null);
            check(refusal.state() == MEMORY && refusal.retryBytes() == cost.bytes() + 2 * row &&
                    b.reservedBytes() == original + held, "Wrong recovery watermark");
            before = b.searchWork();
            check(owner.packingStructure(view) == null && before == b.searchWork(), "Repeated rejected scan");
            b.release(row); held -= row;
            var s = owner.packingStructure(view);
            check(s != null && offer.report(null).state() == PREPARED, "Refusal poisoned the cache");
            var quote = CountPackingAdmission.warm(s);
            before = b.searchWork();
            check(offer.start(b, 1) == null && offer.report(null).state() == MEMORY &&
                    offer.retryBytes() == quote.bytes(), "Core refused without notice");
            check(owner.packingStructure(view) == s && offer.start(b, 1) == null &&
                    before == b.searchWork(), "Rebuilt the descriptor under pressure");
            b.release(held);
            try (var core = offer.start(b, 1)) {
                var start = offer.report(core);
                check(start.state() == UNSERVED && start.serviceWork() == quote.setup() &&
                        start.reclaimableBytes() == quote.bytes(), "Unserved setup lost");
                long limit = start.serviceWork() + start.remaining();
                boolean moved = false;
                while (true) {
                    while (!core.step()) {}
                    if (!core.paused()) break;
                    var snapshot = offer.report(core);
                    if (snapshot.progress() > 0) {
                        moved = true;
                        check(snapshot.state() == PAUSED && snapshot.reclaimableBytes() == 0, "Lost paused state");
                    }
                    before = b.searchWork();
                    check(core.step() && before == b.searchWork() && snapshot.equals(offer.report(core)),
                            "Inspection recharged service");
                    check(limit == snapshot.remaining() + snapshot.serviceWork(), "Extended the same allowance");
                    core.resume(1);
                }
                check(moved && offer.report(core).state() == ENDED, "Did not complete a paid visit");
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
            search.resume(4096);
            while (!search.step()) {}
            check(!search.infeasible() && search.counts() == null && !search.resumable(4096),
                    "Refusal became a proof or busy loop");
            long work = b.searchWork();
            b.release(held);
            check(search.resumable(4096) && work == b.searchWork(), "Missed a released workspace");
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            check(!search.resumable(4096), "A candidate arm cannot prove infeasibility");
            search.mode(CountPortfolioPolicy.Mode.FIRST_WITNESS);
            check(search.resumable(4096), "Lost wakeup across mode change");
            search.resume(4096);
            while (!search.step()) {}
            check(search.packingService() > 0 && !search.infeasible(), "The recovered arm was not served");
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
