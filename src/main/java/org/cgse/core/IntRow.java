// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.Arrays;

/** Append in encounter order. A completed row transfers ownership to its reader. */
final class IntRow {
    private static final int[] EMPTY = new int[0];
    private int[] data = EMPTY;
    private int size;

    void add(int value) {
        if (size == data.length) data = Arrays.copyOf(data, size == 0 ? 4 : Math.multiplyExact(size, 2));
        data[size++] = value;
    }

    int size() { return size; }
    void increment(int index) { data[index]++; }
    int get(int index) { return data[index]; }

    int[] array() {
        return size == data.length ? data : Arrays.copyOf(data, size);
    }
}
