// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;

/** Publicly assembled certificates must preserve the same identity and scope as exported ones. */
public final class CapturedCertificateBoundaryTest {
    private static final BigInteger LARGE = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.TWO);

    private static CapturedProof.Certificate certificate(BigInteger stock) {
        var request = new CapturedProof.Request(0, 1, PlanningInventory.exactSnapshot(Map.of(0, stock)),
                Set.of(), Map.of(), false, false);
        var empty = new CapturedProof.Instruction(CapturedProof.Kind.SEQUENCE, null, List.of(), 1);
        var witness = new CapturedProof.Witness(Map.of(), List.of(empty), Map.of(0, LARGE), Map.of());
        return new CapturedProof.Certificate(new CapturedProof.Snapshot(1, List.of(), true),
                request, new CapturedCatalog.Coverage(1, List.of(), true), witness);
    }

    private static CapturedProof.Replay verify(CapturedProof.Certificate value) {
        return CapturedProof.verify(value, 100_000, 2L << 20);
    }

    private static void exact() {
        var paid = certificate(LARGE);
        var shortByOne = certificate(LARGE.subtract(BigInteger.ONE));
        var copy = certificate(LARGE);
        var enough = verify(paid);
        var shortfall = verify(shortByOne);
        System.out.println("paid=" + enough.execution() + " short=" + shortfall.execution()
                + " equal=" + paid.equals(shortByOne));
        if (enough.execution() != CountProof.Verdict.VERIFIED || shortfall.execution() != CountProof.Verdict.INVALID)
            throw new AssertionError("exact physical witness control");
        if (!copy.equals(paid) || copy.hashCode() != paid.hashCode()) throw new AssertionError("identical requests diverged");
        if (paid.equals(shortByOne) || paid.request().equals(shortByOne.request())
                || new HashSet<>(List.of(paid, shortByOne, copy)).size() != 2)
            throw new AssertionError("exact stock truncated in certificate identity");
    }

    private static CapturedProof.Certificate dynamic() {
        StateFamily<Integer> family = new StateFamily<>() {
            @Override public String id() { return "two-states"; }
            @Override public boolean accepts(Integer key) { return key == 0 || key == 2; }
            @Override public long capacity(Integer key) { return accepts(key) ? 1 : 0; }
            @Override public Integer nominalAfterOne(Integer key) { return null; }
        };
        var candidate = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(0, 1), null, false, false, family);
        var input = new CapturedRecipe.Input<>(1, List.of(candidate));
        var pattern = new CapturedProof.Pattern("r", "r", List.of(input), List.of(new CapturedRecipe.Amount<>(1, 1)), false, true);
        var request = new CapturedProof.Request(1, 1, Map.of(2, 1L), Set.of(), Map.of(), false, true);
        var domain = new CapturedCatalog.DomainCoverage("r", BigInteger.ONE, BigInteger.ONE, List.of(), true);
        return new CapturedProof.Certificate(new CapturedProof.Snapshot(3, List.of(pattern), true),
                request, new CapturedCatalog.Coverage(1, List.of(domain), true), null);
    }

    private static void family() {
        try {
            var replay = verify(dynamic());
            System.out.println("dynamic coverage=" + replay.coverage());
            if (replay.coverage() == CountProof.Verdict.VERIFIED)
                throw new AssertionError("finite certificate omitted the second legal state");
        } catch (IllegalArgumentException | UnsupportedOperationException unsupported) {
            // Constructor or verifier explicitly rejected an unrepresentable family.
        }
    }

    private static void codec() throws IOException {
        var file = Files.createTempFile("captured-family-", ".cgd");
        try {
            try {
                CapturedProof.write(file, dynamic());
            } catch (IllegalArgumentException | UnsupportedOperationException | IOException unsupported) {
                return;
            }
            var read = CapturedProof.read(file);
            if (read.snapshot().patterns().get(0).inputs().get(0).candidates().get(0).family() == null)
                throw new AssertionError("the codec silently dropped a live state family");
        } finally {
            Files.deleteIfExists(file);
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 0) args = new String[]{"exact", "family", "codec"};
        for (String test : args) switch (test) {
            case "exact" -> exact();
            case "family" -> family();
            case "codec" -> codec();
            default -> throw new IllegalArgumentException(test);
        }
    }
}
