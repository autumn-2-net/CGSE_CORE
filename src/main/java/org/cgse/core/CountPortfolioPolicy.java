// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** Count objectives. All owners use the same AnytimeQueue for service. */
final class CountPortfolioPolicy {
    private CountPortfolioPolicy() {}

    static final long MIN_QUANTUM = 4096, MAX_QUANTUM = 32768;

    enum Mode {
        FIRST_WITNESS,
        PROOF,
        IMPROVEMENT
    }
}
