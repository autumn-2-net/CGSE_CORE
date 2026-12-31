// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Map;

/**
 * A bucket, never an equality test. The sum of Map.Entry hashes is independent
 * of registration order and can be updated without visiting the other ports.
 */
record CountPortKey(int size, int sum) {
    static CountPortKey of(Map<?, Long> amounts) {
        if (amounts.size() > 1) throw new IllegalArgumentException("Hash multi-port rows incrementally");
        return new CountPortKey(amounts.size(), amounts.hashCode());
    }

    CountPortKey without(Map.Entry<?, Long> port) {
        return new CountPortKey(size - 1, sum - port.hashCode());
    }
}
