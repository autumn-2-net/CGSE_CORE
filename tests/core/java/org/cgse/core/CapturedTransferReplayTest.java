// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.*;

/** A verified debit must still fund every productive restart. The bound
 * below concerns the unbound supplier domain, not the delivery's binding. */
public final class CapturedTransferReplayTest {
    private static final int T = 0, A = 1, B = 2, X = 3;
    private static final long WORK = 1_000_000, MEMORY = 2L << 20;

    private static Candidate<Integer> cost(int key, long amount) {
        return new Candidate<>(new Amount<>(key, amount), null, false);
    }

    private static Input<Integer> pay(int key, long cost) {
        return new Input<>(1, List.of(cost(key, cost)));
    }

    private static Pattern make(String id, int key, long amount, List<Input<Integer>> slots) {
        return new Pattern(id, id, slots, List.of(new Amount<>(key, amount)), true, true);
    }

    private static Certificate model(List<Pattern> upstream) {
        return model(upstream, 5, Map.of(A, 1L));
    }

    private static Certificate model(List<Pattern> upstream, int size, Map<Integer, Long> stock) {
        var rows = new ArrayList<>(upstream);
        rows.add(make("deliver", T, 1, List.of(pay(A, 1))));
        var request = new Request(T, 1, stock, Set.of(), Map.of(), true, true);
        var code = "deliver#0";
        var recipe = new GraphRecipe<>(code, "deliver", List.of(new GraphRecipe.Slot<>(A, 1L, 0)), Map.of(T, 1L));
        var witness = new Witness(Map.of(code, recipe), List.of(new Instruction(Kind.BATCH, code, List.of(), 1)),
                Map.of(A, BigInteger.ONE), Map.of());
        var binding = new CapturedCatalog.DomainCoverage("deliver", BigInteger.ONE, BigInteger.ONE, List.of(), true);
        return new Certificate(new Snapshot(size, rows, true), request,
                new CapturedCatalog.Coverage(1, List.of(binding), false), witness);
    }

    private static Target anchor(Certificate c) {
        return new Target(c.snapshot(), c.request(), GraphMode.FULL);
    }

    private static boolean replay(Certificate c) {
        var verdict = verifyAgainst(c, anchor(c), WORK, MEMORY);
        if (!verdict.anchored() || verdict.coverage() != VERIFIED ||
                (verdict.execution() != VERIFIED && verdict.execution() != INCOMPLETE)) throw new AssertionError(verdict);
        return verdict.execution() == VERIFIED;
    }

    private static void expect(Certificate proof, boolean accept) {
        if (replay(proof) != accept) throw new AssertionError("expected " + accept + " " + proof.snapshot());
    }

    // Remove one token of each color. A ring of unit transfers
    // conserves their sum, but a gain in any component can restart and
    // grow that component from a single opening token.
    private static Certificate drain(int count, int stride, int gain) {
        var patterns = new ArrayList<Pattern>();
        var stock = new LinkedHashMap<Integer, Long>();
        var initial = new LinkedHashMap<Integer, BigInteger>();
        var debits = new ArrayList<Input<Integer>>();
        var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
        for (int i = 1; i <= count; i++) {
            int next = (i + stride - 1) % count + 1;
            patterns.add(make("p" + i, next, i == gain ? 2 : 1, List.of(pay(i, 1))));
            debits.add(pay(i, 1));
            slots.add(new GraphRecipe.Slot<>(i, 1, i - 1));
            stock.put(i, 1L);
            initial.put(i, BigInteger.ONE);
        }
        patterns.add(make("ship", T, 1, debits));
        var route = new GraphRecipe<>("ship#0", "ship", slots, Map.of(T, 1L));
        var word = new Witness(Map.of(route.id(), route),
                List.of(new Instruction(Kind.BATCH, route.id(), List.of(), 1)), initial, Map.of());
        var binding = new CapturedCatalog.DomainCoverage("ship", BigInteger.ONE, BigInteger.ONE, List.of(), true);
        return new Certificate(new Snapshot(count + 1, patterns, true),
                new Request(T, 1, stock, Set.of(), Map.of(), true, true),
                new CapturedCatalog.Coverage(1, List.of(binding), false), word);
    }

    private static void sharedClosure() {
        for (int stride : new int[]{1, 80, 160}) {
            expect(drain(160, stride, 0), true);
            expect(drain(160, stride, 160), false);
        }
    }

    private static void pendingSources() {
        // Raw material enters at the end. Every intermediate becomes
        // renewable exactly once, even with consumers registered first.
        int length = 256;
        var rows = new ArrayList<Pattern>();
        var alternative = new Input<>(1, List.of(cost(A, 1), cost(B, 1)));
        rows.add(make("restart", A, 2, List.of(alternative)));
        for (int k = B; k <= length; k++)
            rows.add(make("source" + k, k, 1, List.of(pay(k + 1, 1))));
        expect(model(rows, length + 2, Map.of(A, 1L)), true);
        Collections.reverse(rows);
        expect(model(rows, length + 2, Map.of(A, 1L)), true);
        rows.add(make("sink", length + 1, 1, List.of(pay(A, 1))));
        expect(model(rows, length + 2, Map.of(A, 1L)), false);
        expect(model(rows, length + 2, Map.of(A, 2L)), true);
    }

    private static void fundedRing() {
        // A -> 3B, 3x(B -> 2X), 2x(3X -> A). The middle operation
        // reads the same two units of coolant on every firing.
        var rows = new ArrayList<Pattern>();
        rows.add(make("heat", B, 3, List.of(pay(A, 1))));
        rows.add(make("source", 4, 1, List.of(pay(4, 1))));
        rows.add(make("form", A, 1, List.of(pay(X, 3))));
        rows.add(new Pattern("cool", "cool", List.of(pay(B, 1), pay(4, 2)),
                List.of(new Amount<>(X, 2), new Amount<>(4, 2)), true, true));
        expect(model(rows, 5, Map.of(A, 2L, 4, 2L)), true);
        expect(model(rows, 5, Map.of(A, 1L, 4, 2L)), false);
        expect(model(rows, 5, Map.of(A, 2L, 4, 1L)), false);
        rows.set(3, make("cool", X, 2, List.of(pay(B, 1), pay(4, 2))));
        expect(model(rows, 5, Map.of(A, 2L, 4, 6L)), false);
    }

    public static void main(String[] args) {
        sharedClosure();
        pendingSources();
        fundedRing();
        var neutral = make("read", A, 1, List.of(pay(X, 1), pay(A, 1)));
        var safe = model(List.of(neutral));
        expect(safe, true);
        var idle = make("idle", B, 1, List.of(pay(B, 1)));
        var alternatives = new Input<>(1, List.of(cost(A, 1), cost(B, 1)));
        expect(model(List.of(idle, make("branch", A, 1, List.of(alternatives)))), true);
        var mixed = new Input<>(Long.MAX_VALUE, List.of(cost(A, 2), cost(A, 5)), InputMode.MIXED);
        expect(model(List.of(make("huge", A, Long.MAX_VALUE, List.of(mixed)))), true);
        var read = new Input<>(1, List.of(new Candidate<>(new Amount<>(A, 1), A, false)));
        expect(model(List.of(make("gain", X, 1, List.of(read)))), false);
        var coproduct = new Pattern("read", "read", neutral.inputs(), List.of(new Amount<>(A, 1), new Amount<>(X, 1)), true, true);
        var growing = model(List.of(coproduct));
        expect(growing, false);
        if (verifyAgainst(safe, anchor(growing), WORK, MEMORY).coverage() != INVALID)
            throw new AssertionError("unbound product omitted");
        var scoped = new Certificate(new Snapshot(5, safe.snapshot().patterns(), false),
                safe.request(), safe.coverage(), safe.witness());
        expect(scoped, false);
        if (verifyAgainst(safe, anchor(safe), 1, MEMORY).execution() == VERIFIED)
            throw new AssertionError("partial check certified");
        var toB = make("toB", B, 1, List.of(pay(A, 1)));
        var any = new Input<>(1, List.of(cost(A, 2), cost(B, 1)));
        expect(model(List.of(toB, make("gain", A, 2, List.of(any)))), false);

        var raw = make("fresh", B, 1, List.of(pay(X, 1)));
        var dot = make("mix", A, 2, List.of(pay(A, 1), pay(B, 1)));
        expect(model(List.of(raw, dot)), false);
        var loan = new Input<>(1, List.of(new Candidate<>(new Amount<>(X, 1), X, false)));
        var free = make("open", A, 1, List.of(alternatives, loan));
        expect(model(List.of(toB, free)), true);
        // An outside source into B cannot amplify either direction.
        // The missing passive loan has no separate net producer.
        var branch = new Input<>(1, List.of(cost(A, 1), cost(4, 1)));
        var feeder = make("inject", B, 1, List.of(branch, loan));
        expect(model(List.of(feeder, make("convert", A, 1, List.of(pay(B, 2))))), true);
        var joined = make("combine", B, 2, List.of(pay(A, 1), pay(A, 1)));
        expect(model(List.of(joined, make("split", A, 1, List.of(pay(B, 1))))), true);
        // Borrowed outside the ring: B can be reached through A and
        // returned while another key is positively produced.
        var blocked = new Input<>(1, List.of(new Candidate<>(new Amount<>(B, 1), B, false)));
        expect(model(List.of(toB, make("back", A, 1, List.of(pay(B, 1))),
                make("outside", X, 1, List.of(blocked)))), false);

        // Independent exact criterion for the ring a A -> b B,
        // c B -> d A. Growth requires b*d > a*c. The verifier is
        // allowed to leave weighted conservative cases unresolved.
        int verified = 0, grows = 0;
        for (int a = 1; a <= 3; a++) for (int b = 1; b <= 3; b++)
            for (int c = 1; c <= 3; c++) for (int d = 1; d <= 3; d++) {
                var f = make("f", B, b, List.of(pay(A, a)));
                var g = make("g", A, d, List.of(pay(B, c)));
                boolean answer = replay(model(List.of(f, g)));
                if (answer) verified++;
                if (b * d > a * c) grows++;
                if ((answer && b * d > a * c) || (!answer && b <= a && d <= c) ||
                        answer != replay(model(List.of(g, f))))
                    throw new AssertionError(List.of(a, b, c, d, answer));
            }
        System.out.println("81 rings, both orders: verified=" + verified + " growing=" + grows);
    }
}
