// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * One scheduling decision, independent of any plans or proofs published
 * during the visit. A waiting cursor supplies exactly one wake notification.
 * A host may discard that notification without cancelling its underlying work.
 */
public record TaskTransition(TaskState state, CompletableFuture<?> wake) {
    public static final TaskTransition RUNNABLE = new TaskTransition(TaskState.RUNNABLE, null);
    public static final TaskTransition YIELDED = new TaskTransition(TaskState.YIELDED, null);
    public static final TaskTransition FINISHED = new TaskTransition(TaskState.FINISHED, null);

    public TaskTransition {
        if ((Objects.requireNonNull(state) == TaskState.WAITING) != (wake != null))
            throw new IllegalArgumentException("Only a waiting cursor requires a wake notification");
    }

    /** Use an independent completion view for a join owned by the algorithm. */
    public static TaskTransition waiting(CompletableFuture<?> notification) {
        return new TaskTransition(TaskState.WAITING, Objects.requireNonNull(notification));
    }

    static TaskTransition suspended(CompletableFuture<?> dependency) {
        return dependency == null ? YIELDED : waiting(dependency);
    }

    static TaskTransition boundary(boolean done) { return done ? FINISHED : YIELDED; }
    public boolean finished() { return state == TaskState.FINISHED; }
}
