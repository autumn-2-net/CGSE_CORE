// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

/** Read-only row IDs in the owning catalog's order. Never holds request state. */
interface GraphConsumers<K> {
    int[] consumers(K key);
}
