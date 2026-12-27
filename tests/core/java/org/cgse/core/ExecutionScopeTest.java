// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;

import static org.cgse.core.CountProof.Verdict.*;
import static org.cgse.core.ExecutionProof.*;
import static org.cgse.core.ExecutionProof.Kind.*;

/** A required escape from a region is not a closed order. */
public final class ExecutionScopeTest {
    private static final long WORK = 500_000;
    private static List<BigInteger> v(long... input) {
        return Arrays.stream(input).mapToObj(BigInteger::valueOf).toList();
    }

    private static void check(boolean ok, Object what) {
        if (!ok) throw new AssertionError(what);
    }

    private static Certificate proof(Target query, Kind kind, List<List<BigInteger>> states, Set<Integer> marked) {
        return new Certificate("whole_order", kind, query.initial(), query.goal(), query.inputs(),
                query.outputs(), states, marked);
    }

    private static void scopes(Target query, Certificate cert, ExecutorService worker) throws Exception {
        check(verifyAgainst(query, cert, WORK) == VERIFIED, cert);
        var cursor = new Replay(query, cert);
        var steps = 0;
        while ((steps % 2 == 0 ? cursor.advance(1) : worker.submit(() -> cursor.advance(1)).get()) == INCOMPLETE) {
            check(cursor.advance(0) == INCOMPLETE && ++steps < WORK, steps);
        }
        check(cursor.advance(0) == VERIFIED, "completion lost");
        for (int grant = 0; grant <= steps + 1; grant++) {
            long[] used = {0};
            var result = verify(cert, grant, n -> used[0] += n);
            check(used[0] == grant, used[0]);
            check(result == (grant <= steps ? INCOMPLETE : VERIFIED), grant);
        }
        var journal = new CountProof.Journal(1L << 20);
        journal.add(cert);
        var path = Files.createTempFile("region", ".cgp");
        try {
            journal.write(path);
            var copy = CountProof.read(path).executions().get(0);
            check(cert.equals(copy) && verifyAgainst(query, copy, WORK) == VERIFIED, copy);
        } finally {
            Files.deleteIfExists(path);
        }
        var other = new Target(query.goal(), query.goal(), query.inputs(), query.outputs(), query.boundary());
        check(verifyAgainst(other, cert, WORK) == INVALID, "changed stock");
        var changed = new ArrayList<>(query.outputs());
        changed.set(0, v(77, 55));
        check(verifyAgainst(new Target(query.initial(), query.goal(), query.inputs(), changed, query.boundary()),
                cert, WORK) == INVALID, "changed return");
        if (query.inputs().size() > 1) {
            var truncated = new Target(query.initial(), query.goal(), query.inputs().subList(0, 1),
                    query.outputs().subList(0, 1));
            check(verifyAgainst(query, proof(truncated, cert.kind(), cert.states(), cert.marked()), WORK)
                    == INVALID, "omitted transition");
        }
    }

    private static void generated() {
        var rng = new Random(0x6f86d35L);
        for (int trial = 0; trial < 128; trial++) {
            int tokens = 1 + rng.nextInt(5);
            int arcs = 1 + rng.nextInt(7);
            List<List<BigInteger>> from = new ArrayList<>(), to = new ArrayList<>();
            int[] source = new int[arcs], product = new int[arcs], price = new int[arcs];
            for (int i = 0; i < arcs; i++) {
                source[i] = rng.nextInt(3);
                product[i] = rng.nextInt(3);
                price[i] = 1 + rng.nextInt(2);
                long[] a = new long[3], b = new long[3];
                a[source[i]] = b[product[i]] = price[i];
                from.add(v(a));
                to.add(v(b));
            }
            // Independent concrete BFS; total token count is invariant.
            var reached = new LinkedHashSet<List<BigInteger>>();
            var todo = new ArrayDeque<long[]>();
            var start = v(tokens, 0, 0);
            todo.add(new long[]{tokens, 0, 0});
            reached.add(start);
            while (!todo.isEmpty()) {
                var x = todo.remove();
                for (int i = 0; i < arcs; i++) {
                    if (x[source[i]] < price[i]) continue;
                    var y = x.clone();
                    y[source[i]] -= price[i];
                    y[product[i]] += price[i];
                    if (reached.add(v(y))) todo.add(y);
                }
            }
            // All states of mass tokens+1 generate an inductive exclusion.
            var basis = new ArrayList<List<BigInteger>>();
            for (int i = 0; i <= tokens + 1; i++) for (int j = 0; j <= tokens + 1 - i; j++)
                basis.add(v(i, j, tokens + 1 - i - j));
            var target = new Target(start, v(0, 0, tokens + 1), from, to);
            var feasible = new Target(start, List.copyOf(reached).get(reached.size() - 1), from, to);
            for (var type : List.of(FORWARD_BOUNDARY, FORWARD_DOMINANCE, BACKWARD_CLOSURE)) {
                var states = type == BACKWARD_CLOSURE ? basis : List.copyOf(reached);
                var valid = proof(target, type, states, Set.of());
                check(verifyAgainst(target, valid, WORK) == VERIFIED, valid);
                check(verifyAgainst(feasible, valid, WORK) == INVALID, "changed scope");
                check(verifyAgainst(feasible, proof(feasible, type, states, Set.of()), WORK) == INVALID, "reachable");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var a = v(1, 0);
        var b = v(0, 1);
        var c = v(2, 0);
        var pair = List.of(a, b);
        var closed = new Target(a, c, pair, List.of(b, a));
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (var kind : List.of(FORWARD_BOUNDARY, FORWARD_DOMINANCE)) {
                scopes(closed, proof(closed, kind, pair, Set.of()), worker);
                var open = new Target(a, c, pair, List.of(b, c));
                var guarded = new Target(a, c, pair, List.of(b, c), Set.of(1));
                var clause = proof(guarded, kind, pair, Set.of(1));
                scopes(guarded, clause, worker);
                check(verifyAgainst(open, clause, WORK) == INVALID, "exit laundered as closed");
                check(verifyAgainst(guarded, proof(guarded, kind, pair, Set.of(0)), WORK) == INVALID, "wrong exit");
                check(verifyAgainst(open, proof(open, kind, pair, Set.of()), WORK) == INVALID, "unconditional");
            }
            scopes(closed, proof(closed, BACKWARD_CLOSURE, List.of(c, v(1, 1), v(0, 2)), Set.of()), worker);
            check(verifyAgainst(closed, proof(closed, BACKWARD_CLOSURE, List.of(c, v(0, 2)), Set.of()), WORK)
                    == INVALID, "missing predecessor");
            var box = new Target(b, a, List.of(c, b), List.of(v(3, 0), v(0, 2)));
            scopes(box, proof(box, STARTUP_BOX, List.of(), Set.of(1)), worker);
            check(verifyAgainst(box, proof(box, STARTUP_BOX, List.of(), Set.of()), WORK) == INVALID, "enabled growth");
        } finally {
            worker.shutdownNow();
        }
        generated();
    }
}
