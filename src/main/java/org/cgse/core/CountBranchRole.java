// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;

/**
 * A primary branch owns one node of the partition. Root companions may find a
 * point or refute their exact assumption-free domain, but their exhaustion
 * never closes a primary node. The certificate role improves proofs only.
 */
enum CountBranchRole {
    PRIMARY("count_branch"),
    LEARNING_RATE("count_root_learning_rate"),
    LCG("count_root_lcg"),
    CERTIFICATE("count_root_certificate"),
    INTEGER_RELAXATION("count_root_integer_lcg");

    static final List<CountBranchRole> COMPANIONS =
            List.of(LEARNING_RATE, LCG, CERTIFICATE, INTEGER_RELAXATION);

    final String id;

    CountBranchRole(String id) { this.id = id; }

    boolean primary() { return this == PRIMARY; }
    boolean proofOnly() { return this == CERTIFICATE; }
    boolean lcg() { return this == LCG || this == INTEGER_RELAXATION; }
}
