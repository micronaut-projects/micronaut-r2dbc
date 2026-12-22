package io.micronaut.r2dbc.h2

import io.micronaut.context.ApplicationContext
import io.micronaut.context.BeanContext
import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.EachBean
import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Replaces
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import io.micronaut.context.event.BeanCreatedEvent
import io.micronaut.context.event.BeanCreatedEventListener
import io.micronaut.core.order.Ordered
import io.micronaut.core.type.Argument
import io.micronaut.inject.qualifiers.Qualifiers
import io.micronaut.r2dbc.BasicR2dbcProperties
import io.micronaut.r2dbc.R2dbcConnectionFactoryBean
import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.spi.Closeable
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import io.r2dbc.spi.ConnectionFactoryOptions
import io.r2dbc.spi.Wrapped
import jakarta.annotation.PreDestroy
import jakarta.inject.Named
import jakarta.inject.Singleton
import org.reactivestreams.Publisher
import reactor.core.Disposable
import reactor.core.publisher.Mono
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class H2ConnectionFactoryCloseSpec extends Specification {

    void 'the connection pool is closed and its connections released when the context stops'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb?maxSize=3'
        )
        ConnectionPool pool = (ConnectionPool) context.getBean(ConnectionFactory)
        useConnection(pool)

        expect:
        !pool.isDisposed()
        pool.metrics.get().allocatedSize() > 0

        when:
        context.close()

        then:
        pool.isDisposed()
        // the pool releases its connections asynchronously as it is disposed
        new PollingConditions(timeout: 5).eventually {
            assert pool.metrics.get().allocatedSize() == 0
            assert pool.metrics.get().idleSize() == 0
        }
    }

    void 'every data source is closed when the context stops'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb1',
                'r2dbc.datasources.other.url': 'r2dbc:pool:h2:mem:///closedb2',
                'r2dbc.datasources.third.url': 'r2dbc:pool:h2:mem:///closedb3'
        )
        List<ConnectionPool> pools = ['default', 'other', 'third'].collect {
            (ConnectionPool) context.getBean(ConnectionFactory, Qualifiers.byName(it))
        }
        pools.each { useConnection(it) }

        expect:
        pools.unique(false) { System.identityHashCode(it) }.size() == 3
        pools.every { !it.isDisposed() && it.metrics.get().allocatedSize() > 0 }

        when:
        context.close()

        then:
        pools.every { it.isDisposed() }
        new PollingConditions(timeout: 5).eventually {
            assert pools.every { it.metrics.get().allocatedSize() == 0 }
        }
    }

    void 'a connection factory that is not closeable is left alone'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'r2dbc.datasources.default.url': 'r2dbc:h2:mem:///closedb4',
                'r2dbc.datasources.pooled.url': 'r2dbc:pool:h2:mem:///closedb5'
        )
        ConnectionFactory plain = context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionPool pool = (ConnectionPool) context.getBean(ConnectionFactory, Qualifiers.byName('pooled'))

        expect:
        !(plain instanceof Closeable)
        !(plain instanceof Disposable)

        when:
        context.close()

        then:
        noExceptionThrown()
        pool.isDisposed()
    }

    void 'a connection factory that the application creates itself is not closed'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb6'
        )
        ConnectionPool modulePool = (ConnectionPool) context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionPool applicationPool = (ConnectionPool) context.getBean(ConnectionFactory, Qualifiers.byName('application'))

        when:
        context.close()

        then:
        modulePool.isDisposed()
        !applicationPool.isDisposed()

        cleanup:
        applicationPool?.dispose()
    }

    void 'a shared pool that a subclass of the factory returns instead is not closed'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.shared',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb8'
        )

        expect:
        context.getBean(ConnectionFactory, Qualifiers.byName('default')).is(SharedPoolConnectionFactoryBean.SHARED_POOL)

        when:
        context.close()

        then:
        !SharedPoolConnectionFactoryBean.SHARED_POOL.isDisposed()

        when:
        useConnection(SharedPoolConnectionFactoryBean.SHARED_POOL)

        then: 'the shared pool stays usable by its other users'
        noExceptionThrown()
    }

    void 'the pool that a subclass of the factory obtains from it is closed'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.delegating',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb9'
        )
        ConnectionPool pool = (ConnectionPool) context.getBean(ConnectionFactory, Qualifiers.byName('default'))

        expect:
        context.getBean(DelegatingConnectionFactoryBean).created.is(pool)

        when:
        context.close()

        then:
        pool.isDisposed()
    }

    void 'a pool that a subclass in another context shares is closed only by the context that created it'() {
        given:
        ApplicationContext owner = ApplicationContext.run(
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb11'
        )
        ConnectionPool pool = (ConnectionPool) owner.getBean(ConnectionFactory, Qualifiers.byName('default'))
        CrossContextConnectionFactoryBean.shared = pool
        ApplicationContext borrower = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.crossContext',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb12'
        )

        expect:
        borrower.getBean(ConnectionFactory, Qualifiers.byName('default')).is(pool)

        when:
        borrower.close()

        then:
        !pool.isDisposed()

        when:
        useConnection(pool)
        owner.close()

        then:
        pool.isDisposed()

        cleanup:
        CrossContextConnectionFactoryBean.shared = null
        borrower?.close()
        owner?.close()
    }

    void 'the pool behind a decorator that another listener returns in its place is closed'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.wrapping',
                'spec.unwraps': unwraps,
                'r2dbc.datasources.default.url': "r2dbc:pool:h2:mem:///closedb13$unwraps"
        )
        ClosingDecorator decorator = (ClosingDecorator) context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionPool pool = (ConnectionPool) decorator.delegate

        expect:
        (decorator instanceof Wrapped) == unwraps

        when:
        context.close()

        then: 'the pool is closed, and the decorator too if it unwraps to the pool'
        pool.isDisposed()
        decorator.closed == unwraps

        where:
        unwraps << [false, true]
    }

    void 'a shared pool that another listener returns in place of each pool is not closed'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.replacing',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb15',
                'r2dbc.datasources.other.url': 'r2dbc:pool:h2:mem:///closedb17'
        )
        ReplacingListener listener = context.getBean(ReplacingListener)

        expect:
        ['default', 'other'].every {
            context.getBean(ConnectionFactory, Qualifiers.byName(it)).is(SharedPoolConnectionFactoryBean.SHARED_POOL)
        }
        listener.replaced.size() == 2

        when:
        context.close()

        then: 'the pool the module created for each data source is closed'
        listener.replaced.every { ((ConnectionPool) it).isDisposed() }
        !SharedPoolConnectionFactoryBean.SHARED_POOL.isDisposed()

        when:
        useConnection(SharedPoolConnectionFactoryBean.SHARED_POOL)

        then: 'the shared pool stays usable by its other users'
        noExceptionThrown()
    }

    void 'destroying a data source bean leaves a second bean created from its definition open'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb16'
        )
        ConnectionPool first = (ConnectionPool) context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionPool second = (ConnectionPool) context.createBean(ConnectionFactory, Qualifiers.byName('default'))

        expect:
        !first.is(second)

        when:
        context.destroyBean(first)

        then:
        first.isDisposed()
        !second.isDisposed()

        when:
        useConnection(second)

        then: 'the second pool still serves connections'
        noExceptionThrown()

        cleanup:
        second?.dispose()
        context?.close()
    }

    void 'destroying a separately named bean that wraps the pool leaves the pool open'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.separate',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb14'
        )
        ConnectionPool pool = (ConnectionPool) context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionFactory wrapper = context.getBean(ConnectionFactory, Qualifiers.byName('wrapper'))

        expect:
        ((Wrapped) wrapper).unwrap().is(pool)

        when:
        context.destroyBean(wrapper)

        then:
        !pool.isDisposed()

        when:
        useConnection(pool)

        then: 'the data source still serves connections'
        noExceptionThrown()

        when:
        context.close()

        then:
        pool.isDisposed()

        cleanup:
        context?.close()
    }

    void 'destroying a separately named alias of the pool leaves the data source open'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.alias',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb18'
        )
        ConnectionPool pool = (ConnectionPool) context.getBean(ConnectionFactory, Qualifiers.byName('default'))

        expect:
        context.getBean(ConnectionFactory, Qualifiers.byName('alias')).is(pool)

        when:
        context.destroyBean(Argument.of(ConnectionFactory), Qualifiers.byName('alias'))

        then:
        !pool.isDisposed()

        when:
        useConnection((ConnectionPool) context.getBean(ConnectionFactory, Qualifiers.byName('default')))

        then: 'the default data source still serves connections'
        noExceptionThrown()

        when:
        context.close()

        then:
        pool.isDisposed()

        cleanup:
        context?.close()
    }

    void 'the pool behind a decorator that a listener after every other returns is closed when the context stops'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.late',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb19'
        )
        ClosingDecorator decorator = (ClosingDecorator) context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionPool pool = (ConnectionPool) decorator.delegate

        when:
        context.close()

        then:
        pool.isDisposed()
    }

    void 'the pool of a creation that a later listener fails is closed when the context stops'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.throwing',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb20'
        )
        ThrowingListener listener = context.getBean(ThrowingListener)
        ConnectionPool pool = (ConnectionPool) context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        listener.armed = true

        when:
        context.createBean(ConnectionFactory, Qualifiers.byName('default'))

        then:
        thrown(RuntimeException)
        listener.received != null
        !listener.received.is(pool)

        when:
        context.close()

        then:
        ((ConnectionPool) listener.received).isDisposed()
        pool.isDisposed()
    }

    void 'the pool is closed even when its decorator fails to unwrap'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.unwrapFails',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb21'
        )
        FailingUnwrapDecorator decorator = (FailingUnwrapDecorator) context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionPool pool = (ConnectionPool) decorator.delegate

        when:
        context.close()

        then:
        noExceptionThrown()
        pool.isDisposed()
    }

    void 'a bean that uses the pool as it is destroyed can still use it when the context stops'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.dependent',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb22'
        )
        PoolUser user = context.getBean(PoolUser)
        ConnectionPool pool = (ConnectionPool) context.getBean(ConnectionFactory, Qualifiers.byName('default'))

        when:
        context.close()

        then:
        user.usedOnDestroy
        pool.isDisposed()
    }

    void 'destroying a decorated data source bean closes its pool and leaves a decorated second bean of its definition open'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.wrapping',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb23'
        )
        ClosingDecorator first = (ClosingDecorator) context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ClosingDecorator second = (ClosingDecorator) context.createBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionPool firstPool = (ConnectionPool) first.delegate
        ConnectionPool secondPool = (ConnectionPool) second.delegate

        expect:
        !(first instanceof Wrapped)
        !firstPool.is(secondPool)

        when:
        context.destroyBean(first)

        then:
        firstPool.isDisposed()
        !secondPool.isDisposed()

        when:
        useConnection(secondPool)

        then: 'the second pool still serves connections'
        noExceptionThrown()

        cleanup:
        secondPool?.dispose()
        context?.close()
    }

    void 'destroying a shared pool returned for the data source leaves the pool of a later bean of its definition open'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.sharedThenDelegating',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb24'
        )
        ConnectionFactory singleton = context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionPool second = (ConnectionPool) context.createBean(ConnectionFactory, Qualifiers.byName('default'))

        expect:
        singleton.is(SharedPoolConnectionFactoryBean.SHARED_POOL)
        !second.is(singleton)

        when:
        context.destroyBean(singleton)

        then:
        !second.isDisposed()
        !SharedPoolConnectionFactoryBean.SHARED_POOL.isDisposed()

        when:
        useConnection(second)

        then: 'the second pool still serves connections'
        noExceptionThrown()

        cleanup:
        second?.dispose()
        context?.close()
    }

    void 'a pool that the caller of createBean disposes is not retained while the context runs'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb25'
        )
        Object closer = context.getBean(Class.forName('io.micronaut.r2dbc.ConnectionFactoryCloser'))
        ConnectionPool second = (ConnectionPool) context.createBean(ConnectionFactory, Qualifiers.byName('default'))

        expect:
        claimed(closer, second)

        when:
        second.dispose()
        ConnectionPool third = (ConnectionPool) context.createBean(ConnectionFactory, Qualifiers.byName('default'))

        then:
        !claimed(closer, second)
        claimed(closer, third)

        cleanup:
        third?.dispose()
        context?.close()
    }

    void 'destroying a decorated data source bean whose listener creates another bean of its definition closes only its own pool'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.nested',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb26'
        )
        NestingListener listener = context.getBean(NestingListener)
        ClosingDecorator outer = (ClosingDecorator) context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionPool outerPool = (ConnectionPool) outer.delegate
        ConnectionPool nested = (ConnectionPool) listener.nested

        expect:
        nested != null
        !nested.is(outerPool)

        when:
        context.destroyBean(outer)

        then:
        outerPool.isDisposed()
        !nested.isDisposed()

        when:
        useConnection(nested)

        then: 'the nested pool still serves connections'
        noExceptionThrown()

        cleanup:
        nested?.dispose()
        context?.close()
    }

    void 'an unpooled connection factory from createBean is not retained while the context runs'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'r2dbc.datasources.default.url': 'r2dbc:h2:mem:///closedb27'
        )
        Object closer = context.getBean(Class.forName('io.micronaut.r2dbc.ConnectionFactoryCloser'))
        ConnectionFactory singleton = context.getBean(ConnectionFactory, Qualifiers.byName('default'))

        expect:
        !(singleton instanceof Closeable)
        !(singleton instanceof Disposable)
        claimed(closer, singleton)

        when: 'nothing but its claim refers to a second one'
        WeakReference<ConnectionFactory> second = createAndDrop(context)

        then: 'it is collected, so the claim holds neither it nor its bean strongly'
        new PollingConditions(timeout: 10).eventually {
            System.gc()
            assert second.get() == null
        }

        cleanup:
        context?.close()
    }

    void 'the pool behind a decorator that an equal priority listener returns before the closer is called is closed'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.first',
                'spec.unwraps': unwraps,
                'r2dbc.datasources.default.url': "r2dbc:pool:h2:mem:///${database}"
        )
        FirstListener listener = context.getBean(FirstListener)
        ClosingDecorator decorator = (ClosingDecorator) context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionPool pool = (ConnectionPool) decorator.delegate

        expect: 'the listener was called before the closer'
        listener.first

        when:
        context.destroyBean(decorator)

        then: 'a decorator that unwraps to the pool is matched with it'
        pool.isDisposed() == unwraps

        when:
        context.close()

        then: 'the context stopping closes the pool in any case'
        pool.isDisposed()

        cleanup:
        context?.close()

        where:
        unwraps | database
        false   | 'closedb30'
        true    | 'closedb31'
    }

    void 'a closeable decorator of an unpooled connection factory that a listener after every other returns is closed'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.lateUnwrapping',
                'r2dbc.datasources.default.url': 'r2dbc:h2:mem:///closedb29'
        )
        UnwrappingClosingDecorator decorator = (UnwrappingClosingDecorator) context.getBean(ConnectionFactory, Qualifiers.byName('default'))

        expect:
        !(decorator.delegate instanceof Closeable)

        when:
        System.gc()
        context.close()

        then:
        decorator.closed
    }

    void 'destroying a decorated data source bean whose listener caught a failed nested creation closes its own pool'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.nestedFailing',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb28'
        )
        NestedFailingListener listener = context.getBean(NestedFailingListener)
        ClosingDecorator outer = (ClosingDecorator) context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionPool outerPool = (ConnectionPool) outer.delegate
        ConnectionPool failed = (ConnectionPool) listener.failed

        expect:
        failed != null
        !failed.is(outerPool)

        when:
        context.destroyBean(outer)

        then: 'its own pool is closed before the context stops'
        outerPool.isDisposed()

        when:
        context.close()

        then:
        failed.isDisposed()

        cleanup:
        context?.close()
    }

    private static boolean claimed(Object closer, ConnectionFactory connectionFactory) {
        List claims = (List) closer.@claims
        synchronized (claims) {
            claims.any { it.created().is(connectionFactory) }
        }
    }

    private static WeakReference<ConnectionFactory> createAndDrop(ApplicationContext context) {
        new WeakReference<>(context.createBean(ConnectionFactory, Qualifiers.byName('default')))
    }

    def cleanupSpec() {
        SharedPoolConnectionFactoryBean.SHARED_POOL.dispose()
    }

    private static void useConnection(ConnectionPool pool) {
        Mono.usingWhen(
                pool.create(),
                { Connection connection -> Mono.from(connection.validate(io.r2dbc.spi.ValidationDepth.REMOTE)) },
                { Connection connection -> connection.close() }
        ).block()
    }

    @Factory
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec')
    static class ApplicationConnectionFactory {

        @Singleton
        @Named('application')
        ConnectionFactory applicationConnectionFactory() {
            new ConnectionPool(ConnectionPoolConfiguration.builder(
                    ConnectionFactories.get('r2dbc:h2:mem:///closedb7')
            ).build())
        }
    }

    /**
     * A subclass of the factory, as an application declares one, that replaces the beans of the module's factory.
     */
    abstract static class ReplacingConnectionFactoryBean extends R2dbcConnectionFactoryBean {

        @Override
        @EachBean(BasicR2dbcProperties)
        @Replaces(value = ConnectionFactoryOptions.Builder, factory = R2dbcConnectionFactoryBean)
        protected ConnectionFactoryOptions.Builder connectionFactoryOptionsBuilder(BasicR2dbcProperties basicR2dbcProperties) {
            super.connectionFactoryOptionsBuilder(basicR2dbcProperties)
        }

        @Override
        @EachBean(ConnectionFactoryOptions.Builder)
        @Replaces(value = ConnectionFactoryOptions, factory = R2dbcConnectionFactoryBean)
        protected ConnectionFactoryOptions connectionFactoryOptions(ConnectionFactoryOptions.Builder builder) {
            super.connectionFactoryOptions(builder)
        }
    }

    @Factory
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.shared')
    static class SharedPoolConnectionFactoryBean extends ReplacingConnectionFactoryBean {

        static final ConnectionPool SHARED_POOL = new ConnectionPool(ConnectionPoolConfiguration.builder(
                ConnectionFactories.get('r2dbc:h2:mem:///closedb10')
        ).build())

        @Override
        @EachBean(ConnectionFactoryOptions)
        @Context
        @Replaces(value = ConnectionFactory, factory = R2dbcConnectionFactoryBean)
        protected ConnectionFactory connectionFactory(ConnectionFactoryOptions options) {
            SHARED_POOL
        }
    }

    @Factory
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.crossContext')
    static class CrossContextConnectionFactoryBean extends ReplacingConnectionFactoryBean {

        static volatile ConnectionFactory shared

        @Override
        @EachBean(ConnectionFactoryOptions)
        @Context
        @Replaces(value = ConnectionFactory, factory = R2dbcConnectionFactoryBean)
        protected ConnectionFactory connectionFactory(ConnectionFactoryOptions options) {
            shared
        }
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.wrapping')
    static class WrappingListener implements BeanCreatedEventListener<ConnectionFactory> {

        @Override
        ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
            unwraps ? new UnwrappingClosingDecorator(event.bean) : new ClosingDecorator(event.bean)
        }

        @Value('${spec.unwraps:false}')
        boolean unwraps
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.replacing')
    static class ReplacingListener implements BeanCreatedEventListener<ConnectionFactory> {

        final List<ConnectionFactory> replaced = new CopyOnWriteArrayList<>()

        @Override
        ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
            replaced << event.bean
            SharedPoolConnectionFactoryBean.SHARED_POOL
        }
    }

    @Factory
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.sharedThenDelegating')
    static class SharedThenDelegatingConnectionFactoryBean extends ReplacingConnectionFactoryBean {

        private final AtomicInteger created = new AtomicInteger()

        @Override
        @EachBean(ConnectionFactoryOptions)
        @Context
        @Replaces(value = ConnectionFactory, factory = R2dbcConnectionFactoryBean)
        protected ConnectionFactory connectionFactory(ConnectionFactoryOptions options) {
            created.getAndIncrement() == 0 ? SharedPoolConnectionFactoryBean.SHARED_POOL : super.connectionFactory(options)
        }
    }

    @Factory
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.alias')
    static class AliasFactory {

        @Singleton
        @Named('alias')
        ConnectionFactory alias(@Named('default') ConnectionFactory pool) {
            pool
        }
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.nested')
    static class NestingListener implements BeanCreatedEventListener<ConnectionFactory> {

        private final BeanContext beanContext
        private boolean nesting
        volatile ConnectionFactory nested

        NestingListener(BeanContext beanContext) {
            this.beanContext = beanContext
        }

        @Override
        ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
            if (nesting) {
                return event.bean
            }
            nesting = true
            try {
                nested = beanContext.createBean(ConnectionFactory, Qualifiers.byName('default'))
            } finally {
                nesting = false
            }
            new ClosingDecorator(event.bean)
        }
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.nestedFailing')
    static class NestedFailingListener implements BeanCreatedEventListener<ConnectionFactory> {

        private final BeanContext beanContext
        private boolean nesting
        volatile ConnectionFactory failed

        NestedFailingListener(BeanContext beanContext) {
            this.beanContext = beanContext
        }

        @Override
        ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
            if (nesting) {
                failed = event.bean
                throw new IllegalStateException('the nested creation fails after its pool is created')
            }
            nesting = true
            try {
                beanContext.createBean(ConnectionFactory, Qualifiers.byName('default'))
            } catch (RuntimeException ignored) {
                // the outer creation carries on
            } finally {
                nesting = false
            }
            new ClosingDecorator(event.bean)
        }
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.lateUnwrapping')
    static class LateUnwrappingListener implements BeanCreatedEventListener<ConnectionFactory>, Ordered {

        @Override
        int getOrder() {
            LOWEST_PRECEDENCE
        }

        @Override
        ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
            new UnwrappingClosingDecorator(event.bean)
        }
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.first')
    static class FirstListener implements BeanCreatedEventListener<ConnectionFactory>, Ordered {

        private final BeanContext beanContext
        private final boolean unwraps
        volatile boolean first

        FirstListener(BeanContext beanContext, @Value('${spec.unwraps}') boolean unwraps) {
            this.beanContext = beanContext
            this.unwraps = unwraps
        }

        @Override
        int getOrder() {
            HIGHEST_PRECEDENCE
        }

        @Override
        ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
            Object closer = beanContext.getBean(Class.forName('io.micronaut.r2dbc.ConnectionFactoryCloser'))
            // the closer links the claim to the definition when it is called
            first = ((List) closer.@claims).every { it.@definition == null }
            unwraps ? new UnwrappingClosingDecorator(event.bean) : new ClosingDecorator(event.bean)
        }
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.late')
    static class LateDecoratingListener implements BeanCreatedEventListener<ConnectionFactory>, Ordered {

        @Override
        int getOrder() {
            LOWEST_PRECEDENCE
        }

        @Override
        ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
            new ClosingDecorator(event.bean)
        }
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.throwing')
    static class ThrowingListener implements BeanCreatedEventListener<ConnectionFactory> {

        volatile boolean armed
        volatile ConnectionFactory received

        @Override
        ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
            if (armed) {
                received = event.bean
                throw new IllegalStateException('creation fails after the pool is created')
            }
            event.bean
        }
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.unwrapFails')
    static class FailingUnwrapListener implements BeanCreatedEventListener<ConnectionFactory> {

        @Override
        ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
            new FailingUnwrapDecorator(event.bean)
        }
    }

    /**
     * A decorator that claims to unwrap but fails to.
     */
    static class FailingUnwrapDecorator extends ClosingDecorator implements Wrapped<ConnectionFactory> {

        FailingUnwrapDecorator(ConnectionFactory delegate) {
            super(delegate)
        }

        @Override
        ConnectionFactory unwrap() {
            throw new IllegalStateException('cannot unwrap')
        }
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.dependent')
    static class PoolUser {

        final ConnectionFactory connectionFactory
        volatile boolean usedOnDestroy

        PoolUser(@Named('default') ConnectionFactory connectionFactory) {
            this.connectionFactory = connectionFactory
        }

        @PreDestroy
        void useOnDestroy() {
            useConnection((ConnectionPool) connectionFactory)
            usedOnDestroy = true
        }
    }

    /**
     * Decorates a connection factory, as a tracing or proxy integration does, and unwraps to it.
     */
    static class UnwrappingClosingDecorator extends ClosingDecorator implements Wrapped<ConnectionFactory> {

        UnwrappingClosingDecorator(ConnectionFactory delegate) {
            super(delegate)
        }

        @Override
        ConnectionFactory unwrap() {
            delegate
        }
    }

    /**
     * Decorates a connection factory without implementing {@link Wrapped}, and records that it is closed without
     * closing the connection factory it decorates.
     */
    static class ClosingDecorator implements ConnectionFactory, Closeable {

        final ConnectionFactory delegate
        volatile boolean closed

        ClosingDecorator(ConnectionFactory delegate) {
            this.delegate = delegate
        }

        @Override
        Publisher<? extends Connection> create() {
            delegate.create()
        }

        @Override
        ConnectionFactoryMetadata getMetadata() {
            delegate.metadata
        }

        @Override
        Publisher<Void> close() {
            Mono.fromRunnable { closed = true }
        }
    }

    @Factory
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.separate')
    static class SeparateWrapperFactory {

        @Singleton
        @Named('wrapper')
        ConnectionFactory wrapper(@Named('default') ConnectionFactory pool) {
            new WrappingConnectionFactory(pool)
        }
    }

    /**
     * A separately registered connection factory that wraps another and unwraps to it.
     */
    static class WrappingConnectionFactory implements ConnectionFactory, Wrapped<ConnectionFactory> {

        final ConnectionFactory delegate

        WrappingConnectionFactory(ConnectionFactory delegate) {
            this.delegate = delegate
        }

        @Override
        Publisher<? extends Connection> create() {
            delegate.create()
        }

        @Override
        ConnectionFactoryMetadata getMetadata() {
            delegate.metadata
        }

        @Override
        ConnectionFactory unwrap() {
            delegate
        }
    }

    @Factory
    @Requires(property = 'spec.name', value = 'H2ConnectionFactoryCloseSpec.delegating')
    static class DelegatingConnectionFactoryBean extends ReplacingConnectionFactoryBean {

        ConnectionFactory created

        @Override
        @EachBean(ConnectionFactoryOptions)
        @Context
        @Replaces(value = ConnectionFactory, factory = R2dbcConnectionFactoryBean)
        protected ConnectionFactory connectionFactory(ConnectionFactoryOptions options) {
            created = super.connectionFactory(options)
        }
    }
}
