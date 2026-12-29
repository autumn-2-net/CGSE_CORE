// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.Comparator;
import java.util.SplittableRandom;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A worker handoff may occur between projection and exact checks. */
public final class CountPackingRootTransferTest {
    private static final long MEMORY = 16L << 20;
    private static final long GRANT = 2_000_000;

    private static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    private record Box(long[][] a, long[] stock, long[] gain, long target) {
        long produce(boolean[] use) {
            long[] free = stock.clone();
            long made = 0;
            for (int i = 0; i < gain.length; i++) if (use[i]) {
                for (int r = 0; r < free.length; r++)
                    check((free[r] -= a[r][i]) >= 0, "negative stock");
                made = Math.addExact(made, gain[i]);
            }
            return made;
        }
    }

    private static Box generate(long seed, long scale, boolean positive) {
        var rng = new SplittableRandom(seed);
        int n = rng.nextInt(95, 160), m = rng.nextInt(6, 19);
        int take = rng.nextInt(n / 3, 2 * n / 3);
        long[] stock = new long[positive ? m : m + 2], gain = new long[n];
        long[][] a = new long[stock.length][n];
        Integer[] order = new Integer[n];
        double[] priority = new double[n];
        for (int j = 0; j < n; j++) {
            order[j] = j;
            long quantity = 0;
            for (int r = 0; r < m; r++) quantity += a[r][j] = rng.nextLong(1, 1001);
            int bonus = rng.nextInt(20, 521);
            gain[j] = quantity / m + bonus;
            priority[j] = bonus + rng.nextDouble(60.);
            if (!positive) {
                a[m][j] = 4 * (gain[j] / 2);
                a[m + 1][j] = 4 * gain[j] - a[m][j];
            }
            gain[j] *= scale;
            for (var row : a) row[j] *= scale;
        }
        Arrays.sort(order, Comparator.comparingDouble(j -> -priority[j]));
        boolean[] use = new boolean[n];
        long target = 0;
        for (int k = 0; k < take; k++) {
            int j = order[k];
            use[j] = true;
            target += gain[j];
            for (int r = 0; r < stock.length; r++) stock[r] += a[r][j];
        }
        for (int r = 0; r < m; r++) stock[r] += rng.nextLong(1, 80) * scale;
        if (!positive) {
            // These rows consume four times the gain, in multiples of
            // four units. Their usable stock is 4 * (target - scale).
            stock[m] -= scale;
            stock[m + 1] += 3 * scale;
        }
        Box b = new Box(a, stock, gain, target);
        if (positive) check(b.produce(use) == target, "invalid construction");
        return b;
    }

    private record Inputs(Box b, double[] point, double[] price, double[] cost, int[] rank, long[] parent) {}
    private static Inputs release(Box box) {
        int n = box.gain.length, d = box.stock.length;
        var setup = new PlanningBudget(0, 20_000_000, MEMORY, () -> false, System::nanoTime);
        var lp = new CountPackingCore.Relaxation(box.a, box.stock, box.gain, setup);
        while (!lp.done) check(lp.step(), "LP setup");
        double[] price = new double[d], loss = new double[n];
        Arrays.setAll(price, r -> Math.max(0., lp.price(r)));
        Arrays.setAll(loss, j -> Math.abs(lp.cost[j]) * lp.objectiveScale);
        Integer[] idx = new Integer[n];
        Arrays.setAll(idx, i -> i);
        Arrays.sort(idx, Comparator.comparingDouble(j -> loss[j]));
        int[] rank = Arrays.stream(idx).mapToInt(i -> i).toArray();
        // Start with only the highest ranked physically affordable partial order.
        Arrays.sort(idx, Comparator.comparingDouble(j -> -lp.point[j]));
        long[] free = box.stock.clone(), bits = new long[(n + 63) / 64];
        long value = 0;
        outer: for (int j : idx) {
            if (value + box.gain[j] >= box.target) continue;
            for (int r = 0; r < d; r++) if (box.a[r][j] > free[r]) continue outer;
            for (int r = 0; r < d; r++) free[r] -= box.a[r][j];
            bits[j >>> 6] |= 1L << j;
            value += box.gain[j];
        }
        return new Inputs(box, lp.point, price, loss, rank, bits);
    }

    private enum Mode { ORDINARY, PARK, CANCEL, DENY, END }
    private record Receipt(boolean crossed, long work, long peak, String bits) {}

    private static Receipt trial(Inputs x, boolean positive, Mode mode, ExecutorService worker) throws Exception {
        Box b = x.b;
        var meter = new PlanningBudget(0, GRANT, MEMORY, () -> false, System::nanoTime);
        int calls = 0;
        String bits = "";
        long held = 0, spent = -1;
        boolean crossed = false;
        try (var q = CountPackingDiagram.create(b.a, b.stock, b.gain, b.target, x.point,
                x.price, x.cost, x.rank, meter)) {
            if (q == null) return new Receipt(false, meter.searchWork(), meter.peakBytes(), "");
            q.observe(x.parent);
            // A pool of all admissible singletons and the empty selection.
            int[] order = new int[b.gain.length];
            Arrays.setAll(order, j -> order.length - j - 1);
            long[] diff = new long[x.parent.length];
            Arrays.fill(diff, -1L);
            diff[diff.length - 1] >>>= 64 * diff.length - order.length;
            boolean opened = false;
            for (;;) {
                long before = meter.searchWork();
                if (opened) {
                    boolean first = !crossed;
                    crossed = true;
                    if (q.result() != null || meter.searchWork() != before)
                        throw new AssertionError("Polling an interrupted frontier changed its state");
                    if (mode == Mode.END) {
                        spent = before;
                        CountPackingChecks.exhaust(meter, q::advance);
                        check(q.result() == null, "hard stop");
                        break;
                    }
                    if (mode == Mode.CANCEL) {
                        meter.cancel();
                        try {
                            q.advance();
                            throw new AssertionError("cancellation ignored");
                        } catch (CancellationException expected) {
                            break;
                        }
                    }
                    if (mode == Mode.DENY && first) {
                        held = MEMORY - meter.reservedBytes() - 1;
                        check(meter.tryReserve(held), "pressure");
                    }
                }
                boolean done;
                try {
                    done = mode == Mode.PARK && (++calls & 1) != 0
                            ? worker.submit(q::advance).get() : q.advance();
                } catch (PlanningBudget.Exhausted | java.util.concurrent.ExecutionException limit) {
                    check(opened && CountPackingChecks.atLimit(limit, meter) && q.result() == null, "invalid exhaustion");
                    spent = before;
                    break;
                }
                long paid = meter.searchWork() - before;
                check(meter.searchWork() <= GRANT, "overdraw");
                if (!done) {
                    check(paid > 0, "empty visit");
                    continue;
                }
                if (!opened && q.reopen(diff, order)) {
                    opened = true;
                    continue;
                }
                boolean[] y = q.result();
                if (y != null) {
                    check(positive && b.produce(y) >= b.target, "bad physical proposal");
                    check(q.advance() && q.result() == y, "lost proposal");
                    bits = Arrays.toString(y);
                }
                break;
            }
        } finally {
            if (held != 0) meter.release(held);
        }
        long used = spent < 0 ? meter.searchWork() : spent;
        check(meter.reservedBytes() == 0 && used <= GRANT, "accounting");
        return new Receipt(crossed, used, meter.peakBytes(), bits);
    }

    public static void main(String[] args) throws Exception {
        int crossings = 0, recovered = 0;
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < 12; i++) {
                for (boolean positive : new boolean[]{true, false}) {
                    var x = release(generate(731815117L + 19503073L * i, (i & 1) == 0 ? 1 : 1L << 18, positive));
                    var r = trial(x, positive, Mode.ORDINARY, worker);
                    if (!r.crossed) continue;
                    crossings++;
                    check(r.equals(trial(x, positive, Mode.PARK, worker)), "changed across migration");
                    if (crossings <= 4) for (Mode m : new Mode[]{Mode.DENY, Mode.CANCEL, Mode.END})
                        check(trial(x, positive, m, worker).crossed, "boundary not visited");
                    if (!r.bits.isEmpty()) recovered++;
                }
            }
            check(crossings > 0 && recovered > 0, "no transfer receipts");
            System.out.printf("Checked %d handoffs, replayed %d proposals%n", crossings, recovered);
        } finally {
            worker.shutdownNow();
        }
    }
}
