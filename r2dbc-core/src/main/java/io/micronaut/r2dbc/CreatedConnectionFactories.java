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

    private static final WeakIdentityMap<ConnectionFactory, Boolean> CREATED = new WeakIdentityMap<>();

    private CreatedConnectionFactories() {
    }

    /**
     * Records a connection factory that the module created.
     *
     * @param connectionFactory The connection factory
     */
    static void add(ConnectionFactory connectionFactory) {
        CREATED.put(connectionFactory, Boolean.TRUE);
    }

    /**
     * Forgets a connection factory, as the context whose bean it became claims it.
     *
     * @param connectionFactory The connection factory
     * @return Whether the module created it and no context claimed it before
     */
    static boolean remove(ConnectionFactory connectionFactory) {
        return CREATED.remove(connectionFactory) != null;
    }
}
