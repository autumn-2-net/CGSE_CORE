// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Actual owner turns, interrupted propagation and exact reuse across equal rows. */
public final class CountEqualityHandoffTest {
    private static final long SCALE = PlanningBudget.WORK_SCALE;

    private static final class Box {
        final List<ExactLinearProgram.Constraint> rows;
        final BigInteger[] low, high;
        final int[] masks;

        Box(int n, int copies, long rhs) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int i = 0; i < n; i++) terms.put(i, BigInteger.valueOf(11 + i));
            var pair = CountEqualitySupportTest.pair(terms, BigInteger.valueOf(rhs));
            rows = new ArrayList<>();
            for (int i = 0; i < copies; i++) rows.addAll(pair);
            low = new BigInteger[n];
            high = new BigInteger[n];
            masks = new int[n];
            Arrays.fill(low, BigInteger.ZERO);
            Arrays.fill(high, BigInteger.valueOf(15));
            Arrays.fill(masks, 0xffff);
        }

        CountEqualitySupport start(PlanningBudget b) {
            return CountEqualitySupport.create(rows, low, high, CountEqualityQueries.terms(rows), b, null);
        }

        boolean propagate(CountEqualitySupport support, int id) {
            boolean done = support.propagate(id, low, high, masks);
            if (!done) check(support.result() == null, "exposed unfinished endpoints");
            return done;
        }
    }

    private static long drive(PlanningBudget b, int grant, BooleanSupplier step) {
        var route = new AnytimeQueue.Route(new AnytimeQueue(b).add("support"), null);
        long start = b.threadTicks();
        boolean done;
        do {
            long before = b.threadTicks();
            try (var turn = route.enter(grant * SCALE)) { done = step.getAsBoolean(); }
            check(b.threadTicks() - before < (grant + 1L) * SCALE, "unsliced propagation");
        } while (!done);
        return b.threadTicks() - start;
    }

    private static long work(int grant, boolean write) {
        var box = new Box(8, 1024, 812);
        var b = new PlanningBudget(0, 100_000, 1, write ? 1 : 0, 32L << 20, () -> false, System::nanoTime);
        try (var s = box.start(b)) {
            check(s != null && b.threadTicks() == 0, "synchronous construction");
            long model = drive(b, grant, s::prepare);
            check(model > 0 && s.paired(), "no charged pairing");
            var wake = new BitSet();
            long expansion = drive(b, grant, () -> s.expandDomains(i -> {
                check(!wake.get(i), "woke a row twice");
                wake.set(i);
            }));
            check(wake.cardinality() == box.rows.size() && expansion == SCALE * box.rows.size(), "expansion");
            long paid = drive(b, grant, () -> box.propagate(s, 0));
            check(paid > 0 && s.result() == null, "expected unchanged hull");
            long before = b.serviceTicks();
            long repeat = drive(b, grant, () -> box.propagate(s, 1));
            check(repeat == (write ? 0 : paid) && b.serviceTicks() > before + repeat, "incorrect opposite reuse");
            check((b.cachePreparationWork() > 0) == write && b.compilationWork() == 0, "wrong account");
            while (b.tryCacheScan(1)) {}
            box.masks[1] &= ~(1 << 7);
            check(drive(b, grant, () -> box.propagate(s, 2)) > 0, "stale mask");
            box.masks[1] = 0xffff;
            check(drive(b, grant, () -> box.propagate(s, 3)) == repeat, "refused write evicted valid box");
            return model + expansion + paid;
        } finally { check(b.reservedBytes() == 0, "table leak"); }
    }

    private static void exactAfterExpansion() {
        var b = new PlanningBudget(0, 10_000, 1, 16, 1L << 20, () -> false, System::nanoTime);
        var box = new Box(3, 2, 11);
        try (var s = box.start(b)) {
            drive(b, 1, s::prepare);
            check(!box.propagate(s, 0), "expected suspension");
            try {
                box.propagate(s, 1);
                throw new AssertionError("continued another row");
            } catch (IllegalStateException expected) {}
            drive(b, 1, () -> box.propagate(s, 0));
            var result = s.result();
            check(result != null && !result.empty(), "missing interval");
            drive(b, 1, () -> s.expandDomains(i -> {}));
            long before = b.threadTicks();
            for (int id = 0; id < box.rows.size(); id++)
                check(CountEqualityQueries.propagate(s, id, box.low.clone(), box.high.clone(), box.masks.clone()) == result,
                        "lost an already exact support");
            check(b.threadTicks() == before, "lost completed work after expansion");
            box.masks[0] &= ~2;
            drive(b, 1, () -> box.propagate(s, 0));
            check(b.threadTicks() > before && s.result().empty(), "reused the removed unique solution");
        } finally { check(b.reservedBytes() == 0, "exact box leak"); }
    }

    private static void refusal() {
        var b = new PlanningBudget(0, 10_000, 1, 16, 1L << 20, () -> false, System::nanoTime);
        var box = new Box(8, 2, 11);
        try (var s = box.start(b)) {
            drive(b, 1, s::prepare);
            drive(b, 1, () -> box.propagate(s, 0));
            check(s.result() == null, "short mode accepted a wide box");
            drive(b, 1, () -> s.expandDomains(i -> {}));
            check(drive(b, 1, () -> box.propagate(s, 1)) > 0 && s.result() != null && !s.result().empty(),
                    "entry from short mode blocked expansion");
        }
        var reverse = box.rows.get(1);
        var rows = List.of(box.rows.get(0), new ExactLinearProgram.Constraint(
                reverse.terms(), reverse.upper().add(BigInteger.ONE)));
        int[] unpaired = {0};
        try (var search = CountSupportedSearch.create(rows, box.low, box.high, CountEqualityQueries.terms(rows), b, true,
                () -> { throw new AssertionError("unexpected refusal"); }, () -> unpaired[0]++)) {
            drive(b, 1, search::step);
            check(search.step() && unpaired[0] == 1 && search.counts() == null, "unpaired view retained");
        } finally { check(b.reservedBytes() == 0, "unpaired view leak"); }
    }

    private enum Stop { COST, PAIR, EXPAND, SOLVE, CANCEL_WRITE, TIMEOUT_WRITE, WORK }

    private static long stop(Stop stop, long total) {
        var box = new Box(8, 2, 11);
        var ref = new AtomicReference<PlanningBudget>();
        int[] wakes = {0};
        var b = new PlanningBudget(1, stop == Stop.WORK ? PlanningBudget.units(total) - 1 : 10_000, 1, 16, 1L << 20,
                () -> {
                    var budget = ref.get();
                    if (budget == null) return false;
                    long ticks = budget.threadTicks();
                    return switch (stop) {
                        case PAIR -> ticks >= SCALE;
                        case EXPAND -> wakes[0] != 0;
                        case SOLVE -> ticks >= total / 2;
                        case CANCEL_WRITE -> ticks >= total;
                        default -> false;
                    };
                }, () -> stop == Stop.TIMEOUT_WRITE && ref.get() != null && ref.get().threadTicks() >= total ?
                        10_000_000L : 0L);
        ref.set(b);
        try (var s = box.start(b)) {
            drive(b, 1, s::prepare);
            drive(b, 1, () -> s.expandDomains(i -> wakes[0]++));
            drive(b, 1, () -> box.propagate(s, 0));
            check(s.result() != null && !s.result().empty(), "lost completed endpoints");
            if (stop == Stop.COST) return b.threadTicks();
            check(stop == Stop.TIMEOUT_WRITE && b.cachePreparationWork() == 0, "missed interruption");
            try {
                box.propagate(s, 0);
                throw new AssertionError("continued after deadline");
            } catch (PlanningBudget.Exhausted expected) {
                check(expected.limit() == PlanningBudget.Limit.TIMEOUT && total == b.threadTicks(), "wrong stop");
            }
        } catch (CancellationException expected) {
            check(EnumSet.of(Stop.PAIR, Stop.EXPAND, Stop.SOLVE, Stop.CANCEL_WRITE).contains(stop), "wrong cancel");
        } catch (PlanningBudget.Exhausted expected) {
            check(stop == Stop.WORK && expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "incorrect exhaustion");
        } finally { check(b.reservedBytes() == 0, "interrupted workspace leak"); }
        return 0;
    }

    // x + 2y + 3z = 3 removes x = 2 without moving either endpoint.
    // Its explanation must remain owned until all input masks are covered.
    private static void interruptExplanation(boolean pressure) {
        BigInteger[] low = {BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO};
        BigInteger[] high = {BigInteger.valueOf(3), BigInteger.ONE, BigInteger.ONE};
        var rows = CountEqualitySupportTest.pair(Map.of(0, BigInteger.ONE, 1, BigInteger.TWO,
                2, BigInteger.valueOf(3)), BigInteger.valueOf(3));
        boolean[] cancel = {false};
        var b = new PlanningBudget(0, 10_000, 1, 16, 1L << 20, () -> cancel[0], System::nanoTime);
        long lease = 0;
        try (var s = CountEqualityQueries.create(rows, low, high, b);
             var search = new CountLcg(rows, low, high, b)) {
            search.supportEqualities(s);
            check(search.supportDomains(), "missing domains");
            long reserved = -1;
            while (true) {
                long before = b.threadTicks();
                boolean pending = search.supporting();
                if (pending && reserved < 0) {
                    if (pressure) {
                        lease = b.availableBytes() - 1;
                        check(b.tryReserve(lease), "failed to apply pressure");
                    }
                    reserved = b.reservedBytes();
                }
                if (pending && b.reservedBytes() > reserved) cancel[0] = true;
                boolean done = CountFrontierChecks.visit(b, 1, search::step);
                if (pending) check(b.threadTicks() - before < 2 * SCALE, "atomic explanation");
                check(search.counts() == null && !search.infeasible(), "invented a conclusion");
                if (done) {
                    check(pressure && lease > 0, "passed the interruption point");
                    break;
                }
            }
        } catch (CancellationException expected) {
            check(cancel[0] && !pressure, "premature cancellation");
        } finally {
            if (lease > 0) b.release(lease);
            check(b.reservedBytes() == 0, "interrupted explanation leak");
        }
    }

    public static void main(String[] args) {
        long paid = work(1, false);
        check(paid == work(4096, false) && paid == work(1, true) && paid == work(4096, true), "work drift");
        exactAfterExpansion();
        refusal();
        interruptExplanation(false);
        interruptExplanation(true);
        long ticks = stop(Stop.COST, 0);
        for (Stop stop : Stop.values()) if (stop != Stop.COST) stop(stop, ticks);
        System.out.println("CountEqualityHandoffTest: PASS");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
