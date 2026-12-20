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
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;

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
 * <p>Cleanup follows the bean instance that the connection factory was created for, in the context that created it.
 * This listener runs before any other {@link BeanCreatedEventListener}, so it sees the connection factory as the
 * factory method returned it, and {@link ConnectionFactoryOwnershipRecorder}, which runs after them, records it against
 * the bean instance they settled on. When that bean is destroyed, the connection factory created for it is closed, and
 * so is the bean itself if it is a decorator that unwraps to it with {@link Wrapped#unwrap()}. A bean that a listener
 * returned in its place without unwrapping to it, such as a pool shared with other contexts, is not closed. Destroying
 * any other bean, for example a separately named bean that wraps the same pool, or a second bean created from the same
 * definition, closes nothing of this one. A bean that a listener returns in place of several, such as one pool shared
 * by several data sources, is destroyed once, and then the connection factory created for each of them is closed.</p>
 *
 * <p>A listener that has the same order as {@link ConnectionFactoryOwnershipRecorder}, {@link Ordered#LOWEST_PRECEDENCE},
 * may run after it: a bean such a listener returns in place of the connection factory is not known to this listener, and
 * destroying it closes nothing.</p>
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
     * The connection factories the module created that are being created as beans on the current thread, innermost
     * last.
     */
    private final ThreadLocal<Deque<Creation>> creations = new ThreadLocal<>();

    /**
     * The connection factories the module created in this context, by the bean instance they were created for. The bean
     * is held weakly, so one the context does not destroy, such as one from {@code createBean}, can still be collected.
     */
    private final WeakIdentityMap<ConnectionFactory, List<Claim>> owned = new WeakIdentityMap<>();

    @Override
    public int getOrder() {
        // see the connection factory before another listener decorates or replaces it
        return HIGHEST_PRECEDENCE;
    }

    @Override
    public ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
        ConnectionFactory connectionFactory = event.getBean();
        if (CreatedConnectionFactories.remove(connectionFactory)) {
            Deque<Creation> pending = creations.get();
            if (pending == null) {
                pending = new ArrayDeque<>(2);
                creations.set(pending);
            }
            BeanDefinition<?> definition = event.getBeanDefinition();
            // a bean is never created again while it is being created: an earlier creation of the same bean that is
            // still pending failed in a later listener, and is dropped rather than kept
            pending.removeIf(creation -> creation.definition().equals(definition));
            pending.addLast(new Creation(definition, connectionFactory));
        }
        return connectionFactory;
    }

    /**
     * Records the bean that the bean created listeners settled on for a connection factory the module created.
     *
     * @param event The event, after every other listener
     */
    void settled(BeanCreatedEvent<ConnectionFactory> event) {
        Deque<Creation> pending = creations.get();
        if (pending == null) {
            return;
        }
        BeanDefinition<?> definition = event.getBeanDefinition();
        Iterator<Creation> innermost = pending.descendingIterator();
        while (innermost.hasNext()) {
            Creation creation = innermost.next();
            if (creation.definition().equals(definition)) {
                innermost.remove();
                ConnectionFactory bean = event.getBean();
                ConnectionFactory created = creation.connectionFactory();
                // the value must not hold the bean it is the value of
                Claim claim = new Claim(bean == created ? null : created);
                synchronized (owned) {
                    List<Claim> claims = owned.get(bean);
                    if (claims == null) {
                        claims = new ArrayList<>(1);
                        owned.put(bean, claims);
                    }
                    claims.add(claim);
                }
                break;
            }
        }
        if (pending.isEmpty()) {
            creations.remove();
        }
    }

    @Override
    public ConnectionFactory onPreDestroy(BeanPreDestroyEvent<ConnectionFactory> event) {
        ConnectionFactory bean = event.getBean();
        List<Claim> claims;
        synchronized (owned) {
            claims = owned.remove(bean);
        }
        if (claims != null) {
            boolean decorates = false;
            for (Claim claim : claims) {
                ConnectionFactory created = claim.created();
                decorates |= created != null && unwrapsTo(bean, created);
            }
            if (decorates) {
                // a decorator of a connection factory the module created
                close(bean);
            }
            for (Claim claim : claims) {
                ConnectionFactory created = claim.created();
                close(created != null ? created : bean);
            }
        }
        return bean;
    }

    /**
     * Whether a connection factory wraps another, looking through the wrappers between them.
     *
     * @param connectionFactory The connection factory
     * @param wrapped The connection factory it may wrap
     * @return Whether it unwraps to it
     */
    private static boolean unwrapsTo(ConnectionFactory connectionFactory, ConnectionFactory wrapped) {
        @Nullable Object current = connectionFactory;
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
     * A connection factory the module created, while the bean created listeners run for it.
     *
     * @param definition The definition of the bean being created
     * @param connectionFactory The connection factory the module created
     */
    private record Creation(BeanDefinition<?> definition, ConnectionFactory connectionFactory) {
    }

    /**
     * The claim of a bean on a connection factory the module created for it.
     *
     * @param created The connection factory, or {@code null} for the bean itself
     */
    private record Claim(@Nullable ConnectionFactory created) {
    }
}
