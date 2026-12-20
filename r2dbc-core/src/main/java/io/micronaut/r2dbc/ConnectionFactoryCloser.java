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
import io.r2dbc.spi.Wrapped;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Closes the {@link ConnectionFactory} beans that {@link R2dbcConnectionFactoryBean} creates when they are destroyed,
 * for example when the application context stops.
 *
 * <p>A connection factory is closed only if it is closeable: an r2dbc-pool {@code ConnectionPool} implements both
 * {@link Closeable} and {@link Disposable}. A plain driver connection factory is left alone. Only a connection factory
 * that {@link R2dbcConnectionFactoryBean#connectionFactory} created itself is closed: one that a subclass returns
 * instead, such as a pool shared with other contexts, and connection factories created by other beans are left to
 * whoever created them.</p>
 *
 * <p>This listener runs before any other {@link BeanCreatedEventListener}, so it sees each connection factory as the
 * factory method returned it, and claims it for this context and the definition of its bean. When a bean of that
 * definition is destroyed, the connection factory is closed if the bean is that connection factory, or unwraps to it
 * with {@link Wrapped#unwrap()}, or the connection factory is the only one still open for that definition, as it is
 * behind a decorator that does not unwrap. The bean itself is closed too only if it unwraps to the connection factory,
 * so a replacement such as a pool shared with other contexts is not. Destroying a bean of another definition, such as
 * a separately named alias of the same pool, closes nothing. A connection factory that no destroyed bean is matched
 * with, for example because a later listener replaced its bean, or because its creation failed in a later listener, is
 * closed when this context stops.</p>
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

    /**
     * How many wrappers to look through for the connection factory the module created.
     */
    private static final int MAX_UNWRAP_DEPTH = 16;

    private static final Logger LOG = LoggerFactory.getLogger(ConnectionFactoryCloser.class);

    /**
     * The connection factories the module created in this context that are still open, oldest first.
     */
    private final List<Claim> claims = new ArrayList<>();

    @Override
    public int getOrder() {
        // see the connection factory before another listener decorates or replaces it
        return HIGHEST_PRECEDENCE;
    }

    @Override
    public ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
        ConnectionFactory connectionFactory = event.getBean();
        if (CreatedConnectionFactories.remove(connectionFactory)) {
            synchronized (claims) {
                claims.add(new Claim(event.getBeanDefinition(), connectionFactory));
            }
        }
        return connectionFactory;
    }

    @Override
    public ConnectionFactory onPreDestroy(BeanPreDestroyEvent<ConnectionFactory> event) {
        ConnectionFactory bean = event.getBean();
        Claim claim = take(bean, event.getBeanDefinition());
        if (claim != null) {
            ConnectionFactory created = claim.connectionFactory();
            if (bean != created && unwrapsTo(bean, created)) {
                // a decorator of the connection factory the module created
                close(bean);
            }
            close(created);
        }
        return bean;
    }

    /**
     * Closes the connection factories the module created in this context that no destroyed bean was matched with.
     */
    @PreDestroy
    void closeUnmatched() {
        List<Claim> unmatched;
        synchronized (claims) {
            unmatched = new ArrayList<>(claims);
            claims.clear();
        }
        for (Claim claim : unmatched) {
            close(claim.connectionFactory());
        }
    }

    /**
     * Takes the claim that a bean being destroyed is matched with.
     *
     * @param bean The bean
     * @param definition Its definition
     * @return The claim, if any
     */
    private @Nullable Claim take(ConnectionFactory bean, BeanDefinition<?> definition) {
        synchronized (claims) {
            Claim match = null;
            Claim only = null;
            int ofDefinition = 0;
            for (Claim claim : claims) {
                if (claim.definition().equals(definition)) {
                    ofDefinition++;
                    only = claim;
                    if (claim.connectionFactory() == bean || unwrapsTo(bean, claim.connectionFactory())) {
                        match = claim;
                        break;
                    }
                }
            }
            if (match == null && ofDefinition == 1) {
                // the bean is a decorator or replacement that does not unwrap to the only connection factory created
                // for its definition
                match = only;
            }
            if (match != null) {
                claims.remove(match);
            }
            return match;
        }
    }

    /**
     * Whether a connection factory wraps another, looking through the wrappers between them. A wrapper that fails to
     * unwrap does not wrap it.
     *
     * @param connectionFactory The connection factory
     * @param wrapped The connection factory it may wrap
     * @return Whether it unwraps to it
     */
    private static boolean unwrapsTo(ConnectionFactory connectionFactory, ConnectionFactory wrapped) {
        @Nullable Object current = connectionFactory;
        try {
            for (int i = 0; i < MAX_UNWRAP_DEPTH && current instanceof Wrapped<?> wrapper; i++) {
                Object next = wrapper.unwrap();
                if (next == wrapped) {
                    return true;
                }
                if (next == current) {
                    return false;
                }
                current = next;
            }
        } catch (RuntimeException e) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("Error unwrapping R2DBC connection factory {}: {}", connectionFactory, e.getMessage(), e);
            }
        }
        return false;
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

    /**
     * A connection factory the module created, and the definition of the bean it was created for.
     *
     * @param definition The definition of the bean
     * @param connectionFactory The connection factory
     */
    private record Claim(BeanDefinition<?> definition, ConnectionFactory connectionFactory) {
    }
}
