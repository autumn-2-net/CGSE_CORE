// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.*;

/**
 * A paid physical batch fixes a known feasible upper bound. Literal
 * transitions are expanded only in this tiny independent oracle. Compare
 * a detached symbolic exclusion against the entire minimal initial set.
 */
public final class CapturedEnvelopeOracleTest {
    private static final int KEYS = 4;
    private static final long BYTES = 32L << 20;
    private record Move(int[] debit, int[] credit) {}
    private final List<Move> concrete = new ArrayList<>();
    private final List<Pattern> families = new ArrayList<>();
    private final Map<Integer, Long> stock = new TreeMap<>();
    private final Map<Integer, BigInteger> purchases = new TreeMap<>();
    private final Set<Integer> emitted;
    private final int output;
    private final Random rnd;
    private final Witness word;

    private int key() { return 1 + rnd.nextInt(KEYS - 1); }

    private void generate() {
        boolean machine = rnd.nextBoolean();
        var slots = new ArrayList<Input<Integer>>();
        var literal = new ArrayList<Move>();
        var first = new Move(new int[KEYS], new int[KEYS]);
        literal.add(first);
        var out = new ArrayList<Amount<Integer>>();
        int products = 1 + rnd.nextInt(2);
        for (int i = 0; i < products; i++) {
            int k = rnd.nextInt(KEYS), units = 1 + rnd.nextInt(2);
            first.credit[k] += units;
            out.add(new Amount<>(k, units));
        }
        int count = 1 + rnd.nextInt(2);
        for (int a = 0; a < count; a++) {
            var mode = InputMode.values()[rnd.nextInt(3)];
            int copies = 1 + rnd.nextInt(2);
            var options = new ArrayList<Candidate<Integer>>();
            int n = 1 + rnd.nextInt(2);
            for (int i = 0; i < n; i++) {
                int k = key();
                Integer back = rnd.nextInt(3) == 0 ? rnd.nextInt(KEYS) : null;
                boolean setting = rnd.nextInt(8) == 0;
                options.add(new Candidate<>(new Amount<>(k, 1 + rnd.nextInt(2)), back,
                        setting, setting && rnd.nextBoolean()));
            }
            slots.add(new Input<>(copies, options, mode));
            int picks = mode == InputMode.MIXED || mode == InputMode.LEGACY && !machine ? copies : 1;
            for (int i = 0; i < picks; i++) {
                var next = new ArrayList<Move>();
                for (Move before : literal) for (var option : options) {
                    var m = new Move(before.debit.clone(), before.credit.clone());
                    int k = option.stack().what();
                    if (!emitted.contains(k) && !option.reusable())
                        m.debit[k] += Math.toIntExact(option.stack().amount() * (copies / picks));
                    if (option.remaining() != null) m.credit[option.remaining()] += copies / picks;
                    next.add(m);
                }
                literal = next;
            }
        }
        families.add(new Pattern("p" + families.size(), "binding", slots, out, machine, true));
        concrete.addAll(literal);
    }

    CapturedEnvelopeOracleTest(long seed) {
        rnd = new Random(seed);
        emitted = rnd.nextInt(4) == 0 ? Set.of(key()) : Set.of();
        output = 1 + rnd.nextInt(2);
        for (int i = 1; i < KEYS; i++) stock.put(i, 1L + rnd.nextInt(2));
        int count = 1 + rnd.nextInt(4);
        for (int i = 0; i < count; i++) generate();
        var debit = new ArrayList<Input<Integer>>();
        var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
        var amounts = new TreeMap<Integer, BigInteger>();
        var known = new Move(new int[KEYS], new int[KEYS]);
        known.credit[0] = output;
        for (int k = 1; k < KEYS; k++) {
            if (emitted.contains(k) || !debit.isEmpty() && rnd.nextBoolean()) continue;
            long add = 1L + rnd.nextInt(2), amount = stock.get(k) + add;
            known.debit[k] = (int) amount;
            purchases.put(k, valueOf(add));
            amounts.put(k, valueOf(amount));
            slots.add(new GraphRecipe.Slot<>(k, amount, debit.size()));
            var candidate = new Candidate<>(new Amount<>(k, amount), null, false);
            debit.add(new Input<>(1, List.of(candidate)));
        }
        concrete.add(known);
        families.add(new Pattern("paid", "paid", debit, List.of(new Amount<>(0, output)), true, true));
        var recipe = new GraphRecipe<>("paid#0", "paid", slots, Map.of(0, (long) output));
        word = new Witness(Map.of("paid#0", recipe), List.of(new Instruction(Kind.BATCH, "paid#0", List.of(), 1)), amounts, Map.of());
        Collections.shuffle(families, rnd);
    }

    private static boolean covers(int[] a, int[] b) {
        for (int i = 0; i < KEYS; i++) if (a[i] > b[i]) return false;
        return true;
    }

    private List<int[]> frontier() {
        var first = new int[KEYS];
        first[0] = output;
        var all = new ArrayList<int[]>();
        var todo = new ArrayDeque<int[]>();
        all.add(first);
        todo.add(first);
        while (!todo.isEmpty()) {
            var d = todo.remove();
            if (!all.contains(d)) continue;
            for (var edge : concrete) {
                var prior = new int[KEYS];
                for (int j = 0; j < KEYS; j++)
                    prior[j] = Math.addExact(edge.debit[j], Math.max(0, d[j] - edge.credit[j]));
                if (all.stream().anyMatch(b -> covers(b, prior))) continue;
                all.removeIf(b -> covers(prior, b));
                all.add(prior);
                todo.add(prior);
            }
        }
        all.removeIf(d -> d[0] != 0);
        if (all.isEmpty()) throw new AssertionError("lost the known batch");
        return all;
    }

    private static long vectors, offered, excluded, type, pareto, funded, eligible, timeouts, debits, peak;
    private void run(int work) {
        int types = Integer.MAX_VALUE;
        boolean minimal = true;
        for (var d : frontier()) {
            vectors++;
            int used = 0;
            boolean lower = false, payable = true;
            for (int k = 1; k < KEYS; k++) {
                long gap = Math.max(0, d[k] - stock.get(k));
                if (gap > 0) used++;
                long bill = purchases.getOrDefault(k, ZERO).longValueExact();
                if (gap > bill) payable = false;
                if (gap < bill) lower = true;
            }
            if (lower && payable) minimal = false;
            types = Math.min(used, types);
        }
        if (types == 0) funded++;
        if (types == purchases.size() && minimal) eligible++;
        var target = new Target(new Snapshot(KEYS, families, true),
                new Request(0, output, stock, emitted, Map.of(), false, rnd.nextBoolean()), GraphMode.FULL);
        var domain = new CapturedCatalog.DomainCoverage("paid", ONE, ONE, List.of(), true);
        var proof = new Certificate(target.snapshot(), target.request(), new CapturedCatalog.Coverage(0, List.of(domain), false),
                null, new Evidence(GraphMode.FULL, word, purchases, Set.of(), List.of()));
        var budget = new PlanningBudget(0, work, work, 512, BYTES, () -> false, System::nanoTime);
        Set<Claim> claims = Set.of();
        try (var trial = new CapturedEnvelope.Search(proof, budget, null)) {
            while (!trial.step()) {}
            if (trial.result() != null) {
                offered++;
                proof = trial.result();
                claims = proof.evidence().claims();
            }
        } catch (PlanningBudget.Exhausted limited) {
            timeouts++;
        }
        debits += budget.nodes();
        peak = Math.max(peak, budget.metrics().peakReservedBytes());
        if (budget.reservedBytes() != 0) throw new AssertionError("leak");
        var replay = verifyAgainst(proof, target, 2_000_000, 2 * BYTES);
        if (!replay.anchored() || replay.evidence() != VERIFIED || replay.conditional() != VERIFIED ||
                !replay.checked().equals(claims)) throw new AssertionError(replay + " " + proof);
        if (claims.contains(ORIGINAL_INFEASIBLE)) {
            if (types == 0) throw new AssertionError("funded " + proof);
            excluded++;
        }
        if (claims.contains(REFILL_TYPES)) {
            if (types != purchases.size()) throw new AssertionError("cheaper " + types + " " + proof);
            type++;
        }
        if (claims.contains(REFILL_PARETO)) {
            if (!minimal) throw new AssertionError("dominated " + proof);
            pareto++;
        }
    }

    public static void main(String[] args) {
        // A zero-gross cone remains necessary after a positive-gross
        // layer was added at the same symbolic boundary.
        if (args.length == 0) new CapturedEnvelopeOracleTest(1560642938353970852L).run(1200);
        long base = args.length == 0 ? 0x1193fca1L : Long.decode(args[0]);
        int samples = args.length == 0 ? 400 : Integer.parseInt(args[1]);
        int work = args.length == 0 ? 18000 : Integer.parseInt(args[2]);
        var random = new Random(base);
        for (int k = 0; k < samples; k++) {
            long seed = random.nextLong();
            try { new CapturedEnvelopeOracleTest(seed).run(work); }
            catch (RuntimeException | AssertionError ex) { throw new AssertionError("case " + k + " seed " + seed, ex); }
        }
        if (samples >= 400 && (funded == 0 || excluded == 0 || type == 0 || pareto == 0))
            throw new AssertionError("empty projection class");
        System.out.println("frontier=" + vectors + " funded=" + funded + " possibleBoth=" + eligible + " offered=" +
                offered + " excluded=" + excluded + " types=" + type + " Pareto=" + pareto + " limited=" + timeouts +
                " work=" + debits + " peak=" + peak);
    }
}
