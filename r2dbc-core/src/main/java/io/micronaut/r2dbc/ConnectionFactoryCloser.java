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
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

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
 * <p>The factory bean, which {@link ConnectionFactoryCloserBinder} gives this closer, claims each connection factory
 * for this context as it creates it, before any {@link BeanCreatedEventListener} can decorate or replace it. This
 * listener, which runs before the others, then links the claim to the definition of its bean.
 * {@link ConnectionFactoryOwnershipRecorder}, which runs after the other listeners, links the claim to the bean instance
 * they settled on, such as a decorator. When a bean of the same definition is destroyed, the connection factory is
 * closed if the bean is the instance its claim is linked to, or is or unwraps to the connection factory with
 * {@link Wrapped#unwrap()}. The bean itself is closed too only if it unwraps to the connection factory, so a
 * replacement such as a pool shared with other contexts is not. Destroying any other bean, such as a separately named
 * alias of the same pool, or another instance of the same definition, closes nothing of this one.</p>
 *
 * <p>A connection factory that no destroyed bean is matched with, for example because a listener with the same order
 * as this one put a decorator that does not unwrap in its place before it, or one with the same order as the recorder
 * replaced its bean after it, or because its creation failed in a listener, is closed when this context stops. A claim holds a connection factory that cannot be closed, such as a plain driver connection factory,
 * and the bean it is linked to only weakly, so they are collected once nothing else holds them, as a decorator of the
 * connection factory would. A claim whose connection factory is collected, or already disposed, for example by the
 * caller of {@code createBean}, with nothing else to close, is dropped the next time a connection factory is created or
 * destroyed in this context. Such claims do not build up while it runs.</p>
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
     * module created them, and the depth of the stack their bean created listeners are called at. An entry whose
     * creation failed in a later listener is left behind, but it is never linked: a creation that settles is linked to
     * the innermost entry of its definition at its own depth, which a nested creation that failed is deeper than, and
     * an earlier one that failed is older than.
     */
    private final ThreadLocal<Deque<Creation>> creating = new ThreadLocal<>();

    @Override
    public int getOrder() {
        // see the connection factory before another listener decorates or replaces it
        return HIGHEST_PRECEDENCE;
    }

    /**
     * Claims a connection factory for this context, as the factory bean of the context creates it.
     *
     * @param connectionFactory The connection factory
     */
    void created(ConnectionFactory connectionFactory) {
        synchronized (claims) {
            dropFinished();
            claims.add(new Claim(connectionFactory));
        }
    }

    @Override
    public ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
        ConnectionFactory connectionFactory = event.getBean();
        BeanDefinition<?> definition = event.getBeanDefinition();
        Claim claim = claimFor(connectionFactory, definition);
        Deque<Creation> pending = creating.get();
        if (pending == null) {
            pending = new ArrayDeque<>(2);
            creating.set(pending);
        }
        pending.removeIf(Creation::isStale);
        pending.addLast(new Creation(definition, claim, stackDepth()));
        return connectionFactory;
    }

    /**
     * Links the claim on the connection factory that a bean being created is, or already wraps, to its definition.
     *
     * @param bean The bean
     * @param definition Its definition
     * @return The claim, if the module created the connection factory for this bean
     */
    private @Nullable Claim claimFor(ConnectionFactory bean, BeanDefinition<?> definition) {
        synchronized (claims) {
            for (Claim claim : claims) {
                if (claim.definition == null && claim.isOf(bean)) {
                    claim.definition = definition;
                    return claim;
                }
            }
            return null;
        }
    }

    /**
     * The depth of the stack of the current thread. The bean created listeners of a bean are all called from the same
     * frame, so they see the same depth in their {@code onCreated} methods.
     *
     * @return The depth
     */
    static long stackDepth() {
        return StackWalker.getInstance().walk(Stream::count);
    }

    /**
     * Links the claim on the connection factory being created, if the module created it, to the bean that the other
     * listeners settled on.
     *
     * @param event The event, after the other listeners
     * @param depth The depth of the stack in the {@code onCreated} method of the listener that calls this
     */
    void settled(BeanCreatedEvent<ConnectionFactory> event, long depth) {
        Deque<Creation> pending = creating.get();
        if (pending == null) {
            return;
        }
        ConnectionFactory bean = event.getBean();
        Creation match = creationOf(pending, event.getBeanDefinition(), bean, depth);
        if (match != null) {
            pending.remove(match);
            Claim claim = match.claim();
            if (claim != null) {
                claim.settle(bean);
            }
        }
        if (pending.isEmpty()) {
            creating.remove();
        }
    }

    /**
     * Finds the pending creation that a settled bean is the result of: the one whose connection factory the bean is or
     * wraps, else the innermost one of its definition at its stack depth, rather than a nested one that failed, else
     * the innermost one of its definition.
     *
     * @param pending The pending creations, innermost last
     * @param definition The definition of the bean
     * @param bean The bean
     * @param depth The stack depth its listeners are called at
     * @return The creation, if any
     */
    private static @Nullable Creation creationOf(Deque<Creation> pending, BeanDefinition<?> definition,
                                                 ConnectionFactory bean, long depth) {
        Creation atDepth = null;
        Creation innermost = null;
        for (Iterator<Creation> i = pending.descendingIterator(); i.hasNext(); ) {
            Creation creation = i.next();
            if (!creation.isOf(definition)) {
                continue;
            }
            if (creation.isResultOf(bean)) {
                return creation;
            }
            if (atDepth == null && creation.depth == depth) {
                atDepth = creation;
            }
            if (innermost == null) {
                innermost = creation;
            }
        }
        if (atDepth != null) {
            return atDepth;
        }
        return innermost;
    }

    @Override
    public ConnectionFactory onPreDestroy(BeanPreDestroyEvent<ConnectionFactory> event) {
        ConnectionFactory bean = event.getBean();
        Claim claim = take(bean, event.getBeanDefinition());
        ConnectionFactory created = claim != null ? claim.created() : null;
        if (created != null) {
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
            ConnectionFactory created = claim.created();
            if (created != null) {
                close(created);
            }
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
            dropFinished();
            for (Iterator<Claim> i = claims.iterator(); i.hasNext(); ) {
                Claim claim = i.next();
                if (definition.equals(claim.definition) && claim.isOf(bean)) {
                    i.remove();
                    claim.taken = true;
                    return claim;
                }
            }
            return null;
        }
    }

    /**
     * Drops the claims there is nothing left to close for: their connection factory is collected, or already disposed,
     * such as by the caller of {@code createBean}, and their bean is not an open decorator of it.
     */
    private void dropFinished() {
        for (Iterator<Claim> i = claims.iterator(); i.hasNext(); ) {
            Claim claim = i.next();
            ConnectionFactory created = claim.created();
            if (created == null
                || created instanceof Disposable disposable && disposable.isDisposed() && !claim.closesBean(created)) {
                i.remove();
                claim.taken = true;
            }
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
     * A connection factory the module created, the definition of the bean it was created for, once its bean created
     * listeners are called, and the bean instance they settled on, once they have. The connection factory is held strongly only if closing it
     * would do something, and the bean only weakly: whatever destroys the bean holds it.
     */
    private static final class Claim {

        // guarded by claims
        private @Nullable BeanDefinition<?> definition;
        private final @Nullable ConnectionFactory closeable;
        private final WeakReference<ConnectionFactory> connectionFactory;
        private final AtomicReference<@Nullable WeakReference<ConnectionFactory>> bean = new AtomicReference<>();
        private volatile boolean taken;

        Claim(ConnectionFactory connectionFactory) {
            this.closeable = isOpen(connectionFactory) ? connectionFactory : null;
            this.connectionFactory = new WeakReference<>(connectionFactory);
        }

        /**
         * @return The connection factory the module created, unless it was not closeable and is collected
         */
        @Nullable ConnectionFactory created() {
            return closeable != null ? closeable : connectionFactory.get();
        }

        /**
         * @param settled The bean instance the bean created listeners settled on
         */
        void settle(ConnectionFactory settled) {
            bean.set(new WeakReference<>(settled));
        }

        private @Nullable ConnectionFactory linked() {
            WeakReference<ConnectionFactory> settled = bean.get();
            return settled != null ? settled.get() : null;
        }

        /**
         * @param connectionFactory A connection factory
         * @return Whether closing it would do something: it is closeable, and not disposed if it can tell
         */
        private static boolean isOpen(ConnectionFactory connectionFactory) {
            if (connectionFactory instanceof Disposable disposable) {
                return !disposable.isDisposed();
            }
            return connectionFactory instanceof Closeable;
        }

        /**
         * @param created The connection factory of this claim
         * @return Whether its bean is an open decorator of it, which destroying the bean closes
         */
        boolean closesBean(ConnectionFactory created) {
            ConnectionFactory linked = linked();
            return linked != null && linked != created && isOpen(linked) && unwrapsTo(linked, created);
        }

        /**
         * @param candidate A bean being destroyed
         * @return Whether it is the bean of this claim
         */
        boolean isOf(ConnectionFactory candidate) {
            ConnectionFactory linked = linked();
            if (linked != null && (candidate == linked || unwrapsTo(candidate, linked))) {
                return true;
            }
            ConnectionFactory created = created();
            return created != null && (candidate == created || unwrapsTo(candidate, created));
        }
    }

    /**
     * A connection factory bean being created on the current thread. Both its definition and its claim are held
     * weakly, so one whose creation failed holds nothing.
     */
    private static final class Creation {

        private final WeakReference<BeanDefinition<?>> definition;
        private final @Nullable WeakReference<Claim> claim;
        private final long depth;

        Creation(BeanDefinition<?> definition, @Nullable Claim claim, long depth) {
            this.definition = new WeakReference<>(definition);
            this.claim = claim != null ? new WeakReference<>(claim) : null;
            this.depth = depth;
        }

        boolean isOf(BeanDefinition<?> candidate) {
            return candidate.equals(definition.get());
        }

        @Nullable Claim claim() {
            return claim != null ? claim.get() : null;
        }

        /**
         * @param bean A settled bean
         * @return Whether it is, or wraps, the connection factory the module created in this creation
         */
        boolean isResultOf(ConnectionFactory bean) {
            Claim held = claim();
            ConnectionFactory created = held != null ? held.created() : null;
            return created != null && (created == bean || unwrapsTo(bean, created));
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
