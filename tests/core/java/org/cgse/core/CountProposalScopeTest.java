// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.concurrent.FutureTask;

/** A private purchase is not an original-stock success or a source of global cuts. */
public final class CountProposalScopeTest {
    public static void main(String[] args) throws Exception {
        var b = new PlanningBudget(0, 2000, 2000, 8192, 1L << 20, () -> false, System::nanoTime);
        b.enableMetrics();
        var j = new CountProof.Journal(128L << 10);
        b.proofJournal(j);
        b.reserve(1L << 20);
        var parked = new PlanningBudget.Parked() {
            public boolean releaseFor(long shortage) { throw new AssertionError("evicted stock search"); }
        };
        b.parked(parked);
        try (var outer = b.projection()) {
            b.charge(7);
            try (var inner = b.projection()) {
                b.observeCandidate(PlanningBudget.CandidateOrigin.INTEGER_COUNTS)
                        .finish(PlanningBudget.CandidateOutcome.ACCEPTED);
                b.exportProof(sink -> { throw new AssertionError("exported private derivation"); });
                if (b.proofJournal() != null || b.tryReserve(1)) throw new AssertionError("private proof or funds");
            }
            if (b.proofJournal() != null || b.tryReserve(1)) throw new AssertionError("lost nested scope");
            var other = new FutureTask<>(() -> {
                if (b.proofJournal() != j) throw new AssertionError("other worker inherited projection");
                try (var local = b.projection()) {
                    b.charge(4);
                    if (b.proofJournal() != null) throw new AssertionError("journal leaked on migration");
                }
                return b.proofJournal();
            });
            new Thread(other).start();
            if (other.get() != j || b.proofJournal() != null) throw new AssertionError("cross-worker accounting");
        }
        if (b.proofJournal() != j || b.parked(null) != parked || b.searchWork() != 11 ||
                b.candidates().firstVerifiedSearchWork() >= 0) throw new AssertionError("bad owner state");
        b.observeCandidate(PlanningBudget.CandidateOrigin.INTEGER_COUNTS).finish(PlanningBudget.CandidateOutcome.ACCEPTED);
        if (b.candidates().firstVerifiedSearchWork() != 11) throw new AssertionError("missing paid receipt");
        b.release(1L << 20);
        if (b.reservedBytes() != 0) throw new AssertionError("memory leak");
    }
}
