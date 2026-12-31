// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * A worker batch and its owning visit are one lease. Internal queries never
 * install completion callbacks. Only a WAITING transition or a caller asking
 * for its own notification needs a disposable view. A settled batch can
 * still owe a merge or an exceptional result to its coordinator.
 */
final class PlanningWave {
    private final PlanningScheduler.Slice owner;
    private final CompletableFuture<?> completion;

    PlanningWave(PlanningScheduler.Slice owner, PlanningBudget.Phase phase, List<Supplier<Boolean>> tasks) {
        this.owner = owner;
        completion = owner.forkStealing(phase, tasks);
    }

    boolean isDone() { return completion.isDone(); }
    boolean isCompletedExceptionally() { return completion.isCompletedExceptionally(); }
    void join() { completion.join(); }

    static CompletableFuture<?> observe(PlanningWave batch) {
        return batch == null ? null : PlanRetention.observe(batch.completion);
    }

    static boolean inFlight(PlanningWave batch) {
        return batch != null && PlanRetention.inFlight(batch.completion);
    }

    static void releaseAfter(PlanningWave batch, Runnable release) {
        if (batch == null) release.run();
        else batch.owner.releaseAfter(batch.completion, release);
    }
}
