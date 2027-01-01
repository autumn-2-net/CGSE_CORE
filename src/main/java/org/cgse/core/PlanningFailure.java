// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;

/** A completed planning outcome, distinct from a crashed planner or host localization. */
public class PlanningFailure extends RuntimeException {

    private final PlanningStatus status;
    private final String detail;

    public PlanningFailure(PlanningStatus status, String detail) {
        super("Graph crafting: " + status + (detail.isEmpty() ? "" : " (" + detail + ")"));
        this.status = Objects.requireNonNull(status);
        this.detail = detail;
    }

    public PlanningStatus status() {
        return status;
    }

    public String detail() {
        return detail;
    }

    /** Structured outcome for a cause chain; null leaves unexpected errors on the host error path. */
    public static PlanningStatus status(Throwable error) {
        if (PlanRetention.severity(PlanRetention.cause(error)) != 0) return null;
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        while (error != null && seen.add(error)) {
            if (error instanceof PlanningFailure failure) return failure.status();
            if (error instanceof PlanningBudget.Exhausted exhausted)
                return PlanningStatus.stopped(exhausted.limit());
            error = error.getCause();
        }
        return null;
    }
}
