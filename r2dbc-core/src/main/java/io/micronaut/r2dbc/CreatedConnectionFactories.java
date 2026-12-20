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
import io.r2dbc.spi.ConnectionFactory;
import org.jspecify.annotations.Nullable;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.Set;

/**
 * The connection factories that {@link R2dbcConnectionFactoryBean} itself created with
 * {@link io.r2dbc.spi.ConnectionFactories#get(io.r2dbc.spi.ConnectionFactoryOptions)}, so that
 * {@link ConnectionFactoryCloser} closes those and no other, such as a shared pool that a subclass returns instead.
 *
 * <p>Connection factories are compared by identity and held weakly, so one that is never destroyed, for example
 * because its context is never stopped, can still be collected.</p>
 *
 * @author graemerocher
 * @since 7.2.1
 */
@Internal
final class CreatedConnectionFactories {

    private static final ReferenceQueue<ConnectionFactory> COLLECTED = new ReferenceQueue<>();
    private static final Set<Entry> CREATED = new HashSet<>();

    private CreatedConnectionFactories() {
    }

    /**
     * Records a connection factory that the module created.
     *
     * @param connectionFactory The connection factory
     */
    static synchronized void add(ConnectionFactory connectionFactory) {
        expunge();
        CREATED.add(new Entry(connectionFactory, COLLECTED));
    }

    /**
     * Forgets a connection factory, as the context whose bean it became claims it.
     *
     * @param connectionFactory The connection factory
     * @return Whether the module created it and no context claimed it before
     */
    static synchronized boolean remove(ConnectionFactory connectionFactory) {
        expunge();
        return CREATED.remove(new Entry(connectionFactory, null));
    }

    private static void expunge() {
        Reference<? extends ConnectionFactory> collected;
        while ((collected = COLLECTED.poll()) != null) {
            CREATED.remove(collected);
        }
    }

    /**
     * A weak reference to a connection factory that is equal to another only for the same connection factory.
     */
    private static final class Entry extends WeakReference<ConnectionFactory> {

        private final int hash;

        Entry(ConnectionFactory connectionFactory, @Nullable ReferenceQueue<ConnectionFactory> queue) {
            super(connectionFactory, queue);
            this.hash = System.identityHashCode(connectionFactory);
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
            if (!(o instanceof Entry other) || hash != other.hash) {
                return false;
            }
            ConnectionFactory connectionFactory = get();
            return connectionFactory != null && connectionFactory == other.get();
        }
    }
}
