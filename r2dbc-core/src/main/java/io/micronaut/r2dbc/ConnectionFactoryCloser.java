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

import java.lang.ref.WeakReference;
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
 * {@link Closeable} and {@link Disposable}. A plain driver connection factory is left alone. Only a connection factory
 * that {@link R2dbcConnectionFactoryBean#connectionFactory} created itself is closed: one that a subclass returns
 * instead, such as a pool shared with other contexts, and connection factories created by other beans are left to
 * whoever created them.</p>
 *
 * <p>This listener runs before any other {@link BeanCreatedEventListener}, so it sees each connection factory as the
 * factory method returned it, and claims it for this context and the definition of its bean.
 * {@link ConnectionFactoryOwnershipRecorder}, which runs after the other listeners, links the claim to the bean instance
 * they settled on, such as a decorator. When a bean of the same definition is destroyed, the connection factory is
 * closed if the bean is the instance its claim is linked to, or is or unwraps to the connection factory with
 * {@link Wrapped#unwrap()}. The bean itself is closed too only if it unwraps to the connection factory, so a
 * replacement such as a pool shared with other contexts is not. Destroying any other bean, such as a separately named
 * alias of the same pool, or another instance of the same definition, closes nothing of this one.</p>
 *
 * <p>A connection factory that no destroyed bean is matched with, for example because a listener with the same order
 * as the recorder replaced its bean after it, because its creation failed in a later listener, or because a listener
 * caught the failure of a nested creation of the same definition and returned a decorator that does not unwrap, is
 * closed when this context stops. A claim whose connection factory is already disposed, for example by the caller of
 * {@code createBean}, is dropped the next time a connection factory is created or destroyed in this context, so such
 * claims do not build up while it runs.</p>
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
     * The claims on the connection factories the module created in this context that are still open, oldest first.
     */
    private final List<Claim> claims = new ArrayList<>();

    /**
     * The connection factory beans being created on the current thread, innermost last, with their claims if the
     * module created them. An entry whose creation failed in a later listener is left behind, but it is never the
     * innermost entry of its definition once another bean of that definition is created.
     */
    private final ThreadLocal<Deque<Creation>> creating = new ThreadLocal<>();

    @Override
    public int getOrder() {
        // see the connection factory before another listener decorates or replaces it
        return HIGHEST_PRECEDENCE;
    }

    @Override
    public ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
        ConnectionFactory connectionFactory = event.getBean();
        BeanDefinition<?> definition = event.getBeanDefinition();
        Claim claim = null;
        if (CreatedConnectionFactories.remove(connectionFactory)) {
            claim = new Claim(definition, connectionFactory);
            synchronized (claims) {
                dropDisposed();
                claims.add(claim);
            }
        }
        Deque<Creation> pending = creating.get();
        if (pending == null) {
            pending = new ArrayDeque<>(2);
            creating.set(pending);
        }
        pending.removeIf(Creation::isStale);
        pending.addLast(new Creation(definition, claim));
        return connectionFactory;
    }

    /**
     * Links the claim on the connection factory being created, if the module created it, to the bean that the other
     * listeners settled on.
     *
     * @param event The event, after the other listeners
     */
    void settled(BeanCreatedEvent<ConnectionFactory> event) {
        Deque<Creation> pending = creating.get();
        if (pending == null) {
            return;
        }
        BeanDefinition<?> definition = event.getBeanDefinition();
        ConnectionFactory bean = event.getBean();
        Creation match = null;
        for (Iterator<Creation> innermost = pending.descendingIterator(); innermost.hasNext(); ) {
            Creation creation = innermost.next();
            if (creation.isOf(definition)) {
                Claim claim = creation.claim();
                if (claim != null && (claim.connectionFactory == bean || unwrapsTo(bean, claim.connectionFactory))) {
                    // the bean is or wraps the connection factory of this creation
                    match = creation;
                    break;
                }
                if (match == null) {
                    // a decorator that does not unwrap belongs to the innermost creation of its definition, unless a
                    // nested creation of that definition failed in a later listener and the failure was caught
                    match = creation;
                }
            }
        }
        if (match != null) {
            pending.remove(match);
            Claim claim = match.claim();
            if (claim != null) {
                claim.bean = bean;
            }
        }
        if (pending.isEmpty()) {
            creating.remove();
        }
    }

    @Override
    public ConnectionFactory onPreDestroy(BeanPreDestroyEvent<ConnectionFactory> event) {
        ConnectionFactory bean = event.getBean();
        Claim claim = take(bean, event.getBeanDefinition());
        if (claim != null) {
            ConnectionFactory created = claim.connectionFactory;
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
            claim.taken = true;
            close(claim.connectionFactory);
        }
    }

    /**
     * Takes the claim that a bean being destroyed is linked to.
     *
     * @param bean The bean
     * @param definition Its definition
     * @return The claim, if any
     */
    private @Nullable Claim take(ConnectionFactory bean, BeanDefinition<?> definition) {
        synchronized (claims) {
            dropDisposed();
            for (Iterator<Claim> i = claims.iterator(); i.hasNext(); ) {
                Claim claim = i.next();
                if (claim.definition.equals(definition) && claim.isOf(bean)) {
                    i.remove();
                    claim.taken = true;
                    return claim;
                }
            }
            return null;
        }
    }

    /**
     * Drops the claims that nothing is left to close for: the connection factory is already disposed, such as by the
     * caller of {@code createBean}, and its bean is not an open decorator that unwraps to it.
     */
    private void dropDisposed() {
        for (Iterator<Claim> i = claims.iterator(); i.hasNext(); ) {
            Claim claim = i.next();
            if (isDisposed(claim.connectionFactory)) {
                ConnectionFactory linked = claim.bean;
                if (linked == null
                    || linked == claim.connectionFactory
                    || isDisposed(linked)
                    || !unwrapsTo(linked, claim.connectionFactory)) {
                    i.remove();
                    claim.taken = true;
                }
            }
        }
    }

    private static boolean isDisposed(ConnectionFactory connectionFactory) {
        return connectionFactory instanceof Disposable disposable && disposable.isDisposed();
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
     * A connection factory the module created, the definition of the bean it was created for, and the bean instance
     * the bean created listeners settled on, once they have.
     */
    private static final class Claim {

        private final BeanDefinition<?> definition;
        private final ConnectionFactory connectionFactory;
        private volatile @Nullable ConnectionFactory bean;
        private volatile boolean taken;

        Claim(BeanDefinition<?> definition, ConnectionFactory connectionFactory) {
            this.definition = definition;
            this.connectionFactory = connectionFactory;
        }

        /**
         * @param candidate A bean being destroyed
         * @return Whether it is the bean of this claim
         */
        boolean isOf(ConnectionFactory candidate) {
            ConnectionFactory linked = bean;
            if (linked != null && (candidate == linked || unwrapsTo(candidate, linked))) {
                return true;
            }
            return candidate == connectionFactory || unwrapsTo(candidate, connectionFactory);
        }
    }

    /**
     * A connection factory bean being created on the current thread. Both its definition and its claim are held
     * weakly, so one whose creation failed holds nothing.
     */
    private static final class Creation {

        private final WeakReference<BeanDefinition<?>> definition;
        private final @Nullable WeakReference<Claim> claim;

        Creation(BeanDefinition<?> definition, @Nullable Claim claim) {
            this.definition = new WeakReference<>(definition);
            this.claim = claim != null ? new WeakReference<>(claim) : null;
        }

        boolean isOf(BeanDefinition<?> candidate) {
            return candidate.equals(definition.get());
        }

        @Nullable Claim claim() {
            return claim != null ? claim.get() : null;
        }

        /**
         * @return Whether there is nothing left to link: its definition is gone, or its claim is gone or taken
         */
        boolean isStale() {
            if (definition.get() == null) {
                return true;
            }
            if (claim == null) {
                return false;
            }
            Claim held = claim.get();
            return held == null || held.taken;
        }
    }
}
