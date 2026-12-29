// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;

/** Drive the public branch transition until its next transfer of ownership. */
final class BranchTurns {
    private BranchTurns() {}

    static void drive(IntegerCountBranch<?> branch) {
        while (branch.state == IntegerCountBranch.State.OPEN) {
            branch.run(List.of(), List.of(), List.of(), null, () -> false);
        }
    }
}
