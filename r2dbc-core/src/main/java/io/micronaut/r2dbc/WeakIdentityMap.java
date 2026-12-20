/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.r2dbc;

import io.micronaut.core.annotation.Internal;
import org.jspecify.annotations.Nullable;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

/**
 * A map that compares its keys by identity and holds them weakly, so that an entry goes once nothing else holds its
 * key. A value must not hold its key, or the key is never collected.
 *
 * @param <K> The key type
 * @param <V> The value type
 * @author graemerocher
 * @since 7.2.1
 */
@Internal
final class WeakIdentityMap<K, V> {

    private final ReferenceQueue<K> collected = new ReferenceQueue<>();
    private final Map<Key<K>, V> entries = new HashMap<>();

    /**
     * Associates a value with a key.
     *
     * @param key The key
     * @param value The value
     */
    synchronized void put(K key, V value) {
        expunge();
        entries.put(new Key<>(key, collected), value);
    }

    /**
     * Returns the value of a key.
     *
     * @param key The key
     * @return Its value, if any
     */
    synchronized @Nullable V get(K key) {
        expunge();
        return entries.get(new Key<>(key, null));
    }

    /**
     * Removes the value of a key.
     *
     * @param key The key
     * @return The value it had, if any
     */
    synchronized @Nullable V remove(K key) {
        expunge();
        return entries.remove(new Key<>(key, null));
    }

    private void expunge() {
        Reference<? extends K> reference;
        while ((reference = collected.poll()) != null) {
            entries.remove(reference);
        }
    }

    /**
     * A weak reference to a key that is equal to another only for the same key.
     *
     * @param <K> The key type
     */
    private static final class Key<K> extends WeakReference<K> {

        private final int hash;

        Key(K key, @Nullable ReferenceQueue<K> queue) {
            super(key, queue);
            this.hash = System.identityHashCode(key);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(@Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Key<?> other) || hash != other.hash) {
                return false;
            }
            Object key = get();
            return key != null && key == other.get();
        }
    }
}
