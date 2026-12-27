// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;

import org.cgse.core.CapturedProof.*;
import org.cgse.core.CapturedRecipe.Amount;
import org.cgse.core.CapturedRecipe.Candidate;
import org.cgse.core.CapturedRecipe.Input;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Detached integer-price claims assembled without the planner, its exports or the LP. */
public final class CapturedValuationTest {
    private static final int T = 0, A = 1, B = 2, C = 3, D = 4, E = 5, F = 6;
    private static final long WORK = 1_000_000, BYTES = 16L << 20;
    private static final Set<Claim> ALL = Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO);
    private static final Set<Claim> PARETO = Set.of(ORIGINAL_INFEASIBLE, REFILL_PARETO);
    private static final Set<Claim> NEGATIVE = Set.of(ORIGINAL_INFEASIBLE);
    private static final Valuation FIRST = new Valuation(Map.of(A, valueOf(3), B, valueOf(3)), valueOf(4));
    private static final Valuation SECOND = new Valuation(Map.of(C, TWO, D, TWO), valueOf(4));
    private static final Map<Integer, BigInteger> BOTH = Map.of(A, valueOf(3), B, valueOf(3), C, TWO, D, TWO);
    private static final Valuation JOINT = new Valuation(BOTH, valueOf(8));

    public static void main(String[] args) throws IOException {
        Path dir = Path.of("build/test-artifacts/captured-valuation-1116");
        Files.createDirectories(dir);
        var target = original();
        var price = List.of(FIRST, SECOND);
        var proof = paid(target, ALL, price, 0);
        var file = dir.resolve("two-cuts.cgd");
        CapturedProof.write(file, proof);
        check(ByteBuffer.wrap(Files.readAllBytes(file)).getInt() == 0x43474434, "expected CGD4");
        var detached = CapturedProof.read(file);
        check(proof.equals(detached), "lost a cut or changed a sparse binding");
        good(detached, original(), ALL);
        good(paid(target, ALL, List.of(SECOND, FIRST), 0), target, ALL);
        good(paid(target, ALL, List.of(JOINT), 0), target, ALL);
        var local = CapturedProof.verify(detached, WORK, BYTES);
        check(!local.anchored() && local.checked().equals(ALL), "self-contained replay claimed an external order");
        check(CapturedProof.verifyAgainst(detached, original(), 1, BYTES).checked().isEmpty(), "work cutoff");
        check(CapturedProof.verifyAgainst(detached, original(), WORK, 1).checked().isEmpty(), "space cutoff");
        // A second producer can use the same slots. Independent count
        // ceilings now count both lots twice. The two price inequalities
        // are still necessary here and cover both producers.
        var first = target.snapshot().patterns().get(0);
        var sibling = new Pattern("other", first.binding(), first.inputs(), first.outputs(), first.external(), true);
        var doubled = new Target(new Snapshot(7, List.of(first, sibling), true), target.request(), GraphMode.FULL);
        good(paid(doubled, PARETO, price, 0), doubled, PARETO);
        good(paid(target, ALL, List.of(), 0), target, ALL);
        for (var one : List.of(FIRST, SECOND)) {
            // Each valuation can only rule out a decrement in its own group.
            good(paid(target, Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES), List.of(one), 0), target,
                    Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES));
            bad(paid(doubled, PARETO, List.of(one), 0), "lost one price obligation");
            bad(paid(doubled, PARETO, List.of(one, one), 0), "duplicate price replaced an independent obligation");
        }
        bad(paid(doubled, NEGATIVE, List.of(), 0), "activated source mistaken for a stock proof");
        bad(paid(target, ALL, price, 1), "rounded residual mistaken for marginal value");
        var weaker = new Valuation(Map.of(A, valueOf(3), B, TWO, C, TWO, D, TWO), valueOf(8));
        bad(paid(target, ALL, List.of(JOINT, weaker), 0), "unselected B was underpriced in a later cut");
        bad(paid(target, ALL, List.of(new Valuation(BOTH, valueOf(9))), 0), "overpriced production");
        bad(paid(target, ALL, List.of(new Valuation(BOTH, ONE.negate())), 0), "negative production weight");
        bad(paid(target, ALL, List.of(new Valuation(Map.of(A, ZERO), ONE)), 0), "zero price");
        bad(paid(target, ALL, List.of(new Valuation(Map.of(A, ONE.negate()), ONE)), 0), "negative price");
        bad(paid(target, ALL, List.of(new Valuation(Map.of(), ZERO)), 0), "empty separator");
        stockAndThreshold(target, proof);
        unseenAlternatives(target, proof);
        rawWire(dir.resolve("wire.cgd"));
        System.out.println("CapturedValuationTest PASS");
    }

    private static Candidate<Integer> item(int k, long n) {
        return new Candidate<>(new Amount<>(k, n), null, false);
    }

    private static Input<Integer> row(List<Candidate<Integer>> choices) {
        return new Input<>(1, choices, CapturedRecipe.InputMode.INDIVISIBLE);
    }

    private static Pattern source(List<Candidate<Integer>> choices, boolean complete) {
        return new Pattern("make", "host", List.of(row(choices), row(List.of(item(C, 6), item(D, 6)))),
                List.of(new Amount<>(T, 3)), false, complete);
    }

    private static Request request(long n, Map<Integer, Long> stock) {
        return new Request(T, n, stock, Set.of(), Map.of(), false, true);
    }

    private static Target original() {
        // 2 runs of [4 A or 4 B] + [6 C or 6 D] -> 3 T.
        // Each group has exactly one complete stocked lot and needs one more.
        return new Target(new Snapshot(7, List.of(source(List.of(item(A, 4), item(B, 4)), true)), true),
                request(5, Map.of(A, 7L, B, 3L, C, 11L, D, 5L)), GraphMode.FULL);
    }

    private static Certificate paid(Target target, Set<Claim> claims, List<Valuation> cuts, int overpay) {
        var source = target.snapshot().patterns().get(0);
        var total = valueOf(2L * source.inputs().get(0).candidates().size());
        // No expanded prefix, only one ordinal. Every other alternative is still in scope.
        var domain = new CapturedCatalog.DomainCoverage("make", ZERO, total, List.of(ZERO), source.complete());
        var coverage = new CapturedCatalog.Coverage(1, List.of(domain), false);
        var recipe = new GraphRecipe<>("make#0", "host",
                List.of(new GraphRecipe.Slot<>(A, 4, 0), new GraphRecipe.Slot<>(C, 6, 1)), Map.of(T, 3L));
        var program = List.of(new Instruction(Kind.BATCH, "make#0", List.of(), 2));
        var initial = Map.of(A, valueOf(8 + overpay), C, valueOf(12));
        var word = new Witness(Map.of(recipe.id(), recipe), program, initial, Map.of());
        var bill = Map.of(A, valueOf(1 + overpay), C, ONE);
        var e = new Evidence(target.mode(), word, bill, claims, cuts);
        return new Certificate(target.snapshot(), target.request(), coverage, null, e);
    }

    private static void stockAndThreshold(Target target, Certificate original) {
        var more = request(5, Map.of(A, 8L, B, 3L, C, 12L, D, 5L));
        var enough = new Target(target.snapshot(), more, target.mode());
        mismatch(original, enough);
        bad(paid(enough, ALL, List.of(JOINT), 0), "billed existing supply");
        var oldPrice = new Evidence(target.mode(), null, Map.of(), NEGATIVE, List.of(JOINT));
        bad(new Certificate(target.snapshot(), more, original.coverage(), null, oldPrice), "stock now buys both runs");
        var wide = ONE.shiftLeft(70);
        var p = new Target(target.snapshot(), request(5, PlanningInventory.exactSnapshot(
                Map.of(A, 7L, B, 3L, C, 11L, D, 5L, F, wide))), target.mode());
        var r = new Target(target.snapshot(), request(5, PlanningInventory.exactSnapshot(
                Map.of(A, 7L, B, 3L, C, 11L, D, 5L, F, wide.add(ONE)))), target.mode());
        var wideProof = paid(p, ALL, List.of(JOINT), 0);
        good(wideProof, p, ALL);
        mismatch(wideProof, r);
        var six = new Target(target.snapshot(), request(6, target.request().stock()), target.mode());
        // At gross=6, the paid price is 48 and the required value is 36.
        // Each last complete lot is worth 12. Equality cannot rule out one decrement.
        var equal = List.of(new Valuation(BOTH, valueOf(6)));
        good(paid(six, NEGATIVE, equal, 0), six, NEGATIVE);
        // One source alone is already covered by cumulative integer capacity.
        // Duplicate the source to isolate strict price separation at equality.
        var make = target.snapshot().patterns().get(0);
        var copy = new Pattern("copy", make.binding(), make.inputs(), make.outputs(), make.external(), true);
        var alternate = new Target(new Snapshot(7, List.of(make, copy), true), six.request(), six.mode());
        good(paid(alternate, NEGATIVE, equal, 0), alternate, NEGATIVE);
        bad(paid(alternate, PARETO, equal, 0), "zero gap after decrement was declared impossible");
        good(paid(alternate, PARETO, List.of(new Valuation(BOTH, valueOf(7))), 0), alternate, PARETO);
        good(paid(six, ALL, List.of(new Valuation(BOTH, valueOf(7))), 0), six, ALL);
        mismatch(original, six);
        var ordinary = new Target(target.snapshot(), target.request(), GraphMode.ACYCLIC);
        mismatch(original, ordinary);
        bad(paid(ordinary, ALL, List.of(JOINT), 0), "restricted domain lifted");
    }

    private static void unseenAlternatives(Target target, Certificate original) {
        var make = target.snapshot().patterns().get(0);
        var overlap = source(List.of(item(A, 4), item(B, 4), item(C, 6)), true);
        var shared = new Target(new Snapshot(7, List.of(overlap), true), target.request(), target.mode());
        mismatch(original, shared);
        // Choosing C for both groups can trade A+C for a single C bill. The old
        // two-key bill is still Pareto minimal, but is no longer cardinality optimal.
        good(paid(shared, PARETO, List.of(JOINT), 0), shared, PARETO);
        bad(paid(shared, ALL, List.of(JOINT), 0), "overlap counted as two necessary types");

        var cheap = source(List.of(item(A, 4), item(B, 4), item(E, 1)), true);
        var changed = new Target(new Snapshot(7, List.of(cheap), true), target.request(), target.mode());
        bad(paid(changed, NEGATIVE, List.of(JOINT), 0), "unpriced choice outside the expanded prefix");
        var truncated = new Target(new Snapshot(7, List.of(make), false), target.request(), target.mode());
        bad(paid(truncated, ALL, List.of(JOINT), 0), "provider capture incomplete");
        var partial = new Target(new Snapshot(7, List.of(source(make.inputs().get(0).candidates(), false)), true),
                target.request(), target.mode());
        bad(paid(partial, ALL, List.of(JOINT), 0), "candidate capture incomplete");

        var rawReturn = new Candidate<>(new Amount<>(E, 1), A, false);
        var config = new Candidate<>(new Amount<>(A, 1), null, true, false);
        var produces = new Valuation(Map.of(A, valueOf(3), B, valueOf(3), C, TWO, D, TWO, E, valueOf(3)), valueOf(8));
        for (var candidate : List.of(rawReturn, config)) {
            var other = appended(target, row(List.of(candidate)), 1);
            var copy = new Pattern("other", make.binding(), make.inputs(), make.outputs(), make.external(), true);
            var alt = new Target(new Snapshot(7, List.of(make, copy, other.snapshot().patterns().get(1)), true),
                    target.request(), target.mode());
            // The selected binding is unchanged. An unvisited return or configuration
            // disables rounding on A. Its single-unit marginal no longer exceeds slack.
            good(paid(alt, NEGATIVE, List.of(produces), 0), alt, NEGATIVE);
            bad(paid(alt, PARETO, List.of(produces), 0), "applied raw granularity to a non-raw key");
        }
        var emitsTarget = new Candidate<>(new Amount<>(E, 1), T, false);
        bad(paid(appended(target, row(List.of(emitsTarget)), 1), NEGATIVE, List.of(JOINT), 0),
                "ignored gross credit from a late target return");
        var wrongConfig = new Candidate<>(new Amount<>(E, 1), null, false, true);
        bad(paid(appended(target, row(List.of(wrongConfig)), 1), NEGATIVE, List.of(JOINT), 0),
                "reusable without configuration");
        for (long count : new long[]{-1, 0}) {
            var invalid = new Candidate<>(new Amount<>(E, count), null, true, false);
            bad(paid(appended(target, row(List.of(invalid)), 1), NEGATIVE, List.of(JOINT), 0),
                    "nonpositive unvisited configuration");
            var multiplier = new Input<>(count, List.of(item(E, 1)));
            bad(paid(appended(target, multiplier, 1), NEGATIVE, List.of(JOINT), 0), "nonpositive multiplier");
        }
        bad(paid(appended(target, row(List.of(item(E, 1))), -1), NEGATIVE, List.of(JOINT), 0), "negative yield");
    }

    private static Target appended(Target t, Input<Integer> late, long output) {
        var extra = new Pattern("extra", "extra", List.of(late), List.of(new Amount<>(F, output)), false, true);
        return new Target(new Snapshot(7, List.of(t.snapshot().patterns().get(0), extra), true), t.request(), t.mode());
    }

    // Independent CGD4 bytes, including the count of valuations. A known empty catalog
    // has a closed stock obstruction without a binding, witness or price vector.
    private static void rawWire(Path path) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeInt(0x43474434); out.writeInt(1); out.writeBoolean(true); out.writeInt(0);
        out.writeInt(T); out.writeLong(1); out.writeInt(0); out.writeInt(0); out.writeInt(0);
        out.writeBoolean(false); out.writeBoolean(true);
        out.writeLong(0); out.writeBoolean(false); out.writeInt(0);
        int mode = bytes.size();
        out.writeBoolean(true); out.writeInt(1); out.writeInt(0);
        int cuts = bytes.size();
        out.writeInt(0); out.writeBoolean(false); out.flush();
        var wire = bytes.toByteArray();
        Files.write(path, wire);
        var subject = new Target(new Snapshot(1, List.of(), true), request(1, Map.of()), GraphMode.FULL);
        var proof = CapturedProof.read(path);
        var replay = CapturedProof.verifyAgainst(proof, subject, WORK, BYTES);
        check(replay.anchored() && replay.checked().equals(NEGATIVE) && replay.evidence() == VERIFIED &&
                replay.execution() == INCOMPLETE && replay.conditional() == INCOMPLETE, "independent CGD4 wire " + replay);
        CapturedProof.write(path, proof);
        check(Arrays.equals(wire, Files.readAllBytes(path)), "empty CGD4 layout changed");
        var malformed = wire.clone();
        malformed[mode] = 2;
        rejectWire(path, malformed);
        rejectWire(path, ByteBuffer.wrap(wire.clone()).putInt(mode + 1, Integer.MIN_VALUE).array());
        rejectWire(path, ByteBuffer.wrap(wire.clone()).putInt(cuts, -1).array());
        rejectWire(path, ByteBuffer.wrap(wire.clone()).putInt(cuts, 1_000_001).array());
        rejectWire(path, Arrays.copyOf(wire, wire.length + 1));
    }

    private static void rejectWire(Path file, byte[] data) throws IOException {
        Files.write(file, data);
        try { CapturedProof.read(file); } catch (IOException expected) { return; }
        throw new AssertionError("invalid CGD4 framing accepted");
    }

    private static void good(Certificate proof, Target target, Set<Claim> claims) {
        var replay = CapturedProof.verifyAgainst(proof, target, WORK, BYTES);
        check(replay.anchored() && replay.coverage() == VERIFIED && replay.evidence() == VERIFIED &&
                replay.checked().equals(claims) && replay.conditional() == VERIFIED && !replay.witnessPresent() &&
                replay.execution() == INCOMPLETE, "valid conditional evidence lost " + replay);
    }

    private static void bad(Certificate proof, String message) {
        var replay = CapturedProof.verify(proof, WORK, BYTES);
        check(replay.evidence() == INVALID && replay.checked().isEmpty(), message + " " + replay);
    }

    private static void mismatch(Certificate proof, Target target) {
        var replay = CapturedProof.verifyAgainst(proof, target, WORK, BYTES);
        check(!replay.anchored() && replay.coverage() == INVALID && replay.checked().isEmpty(), "scope mismatch " + replay);
    }

    private static void check(boolean pass, String detail) {
        if (!pass) throw new AssertionError(detail);
    }
}
