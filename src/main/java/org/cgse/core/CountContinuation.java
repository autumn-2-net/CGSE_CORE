// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;

/** An owned specialist frontier. Pausing does not finish the finite search or prove anything. */
interface CountContinuation extends CountCursor {
    /** A completed contradiction for the exact rows and intervals passed to this search. */
    interface WithProof extends CountContinuation, CountCursor.Proving {}

    boolean matches(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper);
    long work();
}
