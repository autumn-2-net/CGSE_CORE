// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** Scheduling state after an atomic advance. No state implies a mathematical conclusion. */
public enum TaskState {
    /** Ready for another transition within the current visit. */
    RUNNABLE,
    /** Give up the rest of the visit and compete again. */
    YIELDED,
    /** Resume only following a dependency notification. */
    WAITING,
    /** No more transitions. Previously issued events remain valid. */
    FINISHED
}
