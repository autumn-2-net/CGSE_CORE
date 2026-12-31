// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** Observable output of a search, independent of its scheduling state. */
public enum AlgorithmEvent {
    CANDIDATE, CONSTRAINT, CONFLICT, PROOF, IMPROVEMENT
}
