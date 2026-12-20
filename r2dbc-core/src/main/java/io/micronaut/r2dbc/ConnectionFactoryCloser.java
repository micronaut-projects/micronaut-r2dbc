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
import io.micronaut.core.order.Ordered;
import io.micronaut.inject.BeanDefinition;
import io.r2dbc.spi.Closeable;
import io.r2dbc.spi.ConnectionFactory;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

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
 * <p>Cleanup follows the bean that the connection factory was created for, in the context that created it. This
 * listener runs before any other {@link BeanCreatedEventListener}, so it sees the connection factory as the factory
 * method returned it, and records it against the definition of its bean. When that bean is destroyed, the bean as the
 * other listeners left it, such as a decorator, is closed, then the connection factory created for it. Destroying any
 * other bean, for example a separately named bean that wraps the same pool, or the same pool in another context,
 * closes nothing.</p>
 *
 * @author graemerocher
 * @since 7.2.1
 */
@Singleton
@Internal
final class ConnectionFactoryCloser implements BeanCreatedEventListener<ConnectionFactory>,
    BeanPreDestroyEventListener<ConnectionFactory>, Ordered {

    /**
     * How long to wait for a connection factory to close.
     */
    static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(30);

    private static final Logger LOG = LoggerFactory.getLogger(ConnectionFactoryCloser.class);

    /**
     * The connection factories the module created in this context, by the definition of the bean they were created
     * for.
     */
    private final Map<BeanDefinition<?>, ConnectionFactory> owned = new HashMap<>();

    @Override
    public int getOrder() {
        // see the connection factory before another listener decorates or replaces it
        return HIGHEST_PRECEDENCE;
    }

    @Override
    public ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
        ConnectionFactory connectionFactory = event.getBean();
        if (CreatedConnectionFactories.remove(connectionFactory)) {
            synchronized (owned) {
                owned.put(event.getBeanDefinition(), connectionFactory);
            }
        }
        return connectionFactory;
    }

    @Override
    public ConnectionFactory onPreDestroy(BeanPreDestroyEvent<ConnectionFactory> event) {
        ConnectionFactory connectionFactory = event.getBean();
        ConnectionFactory created;
        synchronized (owned) {
            created = owned.remove(event.getBeanDefinition());
        }
        if (created != null) {
            if (connectionFactory != created) {
                // a decorator that another listener returned in place of the connection factory
                close(connectionFactory);
            }
            close(created);
        }
        return connectionFactory;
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
