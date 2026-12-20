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

import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import io.micronaut.context.event.BeanPreDestroyEvent;
import io.micronaut.context.event.BeanPreDestroyEventListener;
import io.micronaut.core.annotation.Internal;
import io.r2dbc.spi.Closeable;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.Wrapped;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Closes the {@link ConnectionFactory} beans that {@link R2dbcConnectionFactoryBean} creates when they are destroyed,
 * for example when the application context stops.
 *
 * <p>A connection factory is closed only if it is closeable: an r2dbc-pool {@code ConnectionPool} implements both
 * {@link Closeable} and {@link Disposable}. A plain driver connection factory is left alone. Only the connection
 * factory that {@link R2dbcConnectionFactoryBean#connectionFactory} created itself is closed: one that a subclass
 * returns instead, such as a pool shared with other contexts, and connection factories created by other beans are left
 * to whoever created them.</p>
 *
 * <p>The connection factory belongs to the context whose bean it became first: one that a subclass in another context
 * returns as well, for example to share it, is not closed when that other context stops.</p>
 *
 * <p>A bean that wraps the connection factory the module created, for example one that another
 * {@link BeanCreatedEventListener} returns in its place, is closed too, as is the connection factory it wraps, if it
 * unwraps to it with {@link Wrapped#unwrap()}.</p>
 *
 * @author graemerocher
 * @since 7.2.1
 */
@Singleton
@Internal
final class ConnectionFactoryCloser implements BeanCreatedEventListener<ConnectionFactory>,
    BeanPreDestroyEventListener<ConnectionFactory> {

    /**
     * How long to wait for a connection factory to close.
     */
    static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(30);

    /**
     * How many wrappers to look through for the connection factory the module created.
     */
    private static final int MAX_UNWRAP_DEPTH = 16;

    private static final Logger LOG = LoggerFactory.getLogger(ConnectionFactoryCloser.class);

    /**
     * The connection factories of this context that the module created.
     */
    private final Set<ConnectionFactory> owned = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

    @Override
    public ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
        ConnectionFactory connectionFactory = event.getBean();
        ConnectionFactory created = find(connectionFactory, CreatedConnectionFactories::remove);
        if (created != null) {
            owned.add(created);
        }
        return connectionFactory;
    }

    @Override
    public ConnectionFactory onPreDestroy(BeanPreDestroyEvent<ConnectionFactory> event) {
        ConnectionFactory connectionFactory = event.getBean();
        ConnectionFactory created = find(connectionFactory, owned::remove);
        if (created != null) {
            close(connectionFactory);
            if (created != connectionFactory) {
                close(created);
            }
        }
        return connectionFactory;
    }

    /**
     * Finds the connection factory that matches, looking through the wrappers around it.
     *
     * @param connectionFactory The connection factory, which may wrap the one that matches
     * @param matches Whether a connection factory matches
     * @return The connection factory that matches, if any
     */
    private static @Nullable ConnectionFactory find(ConnectionFactory connectionFactory, Predicate<ConnectionFactory> matches) {
        Object current = connectionFactory;
        for (int i = 0; i < MAX_UNWRAP_DEPTH && current instanceof ConnectionFactory candidate; i++) {
            if (matches.test(candidate)) {
                return candidate;
            }
            if (!(candidate instanceof Wrapped<?> wrapped)) {
                return null;
            }
            current = wrapped.unwrap();
            if (current == candidate) {
                return null;
            }
        }
        return null;
    }

    private static void close(ConnectionFactory connectionFactory) {
        try {
            if (connectionFactory instanceof Closeable closeable) {
                Mono.from(closeable.close()).block(CLOSE_TIMEOUT);
            } else if (connectionFactory instanceof Disposable disposable) {
                disposable.dispose();
            }
        } catch (RuntimeException e) {
            if (LOG.isWarnEnabled()) {
                LOG.warn("Error closing R2DBC connection factory {}: {}", connectionFactory, e.getMessage(), e);
            }
        }
    }
}
