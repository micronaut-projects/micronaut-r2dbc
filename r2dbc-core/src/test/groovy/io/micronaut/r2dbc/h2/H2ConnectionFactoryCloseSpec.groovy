package io.micronaut.r2dbc.h2

import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.EachBean
import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Replaces
import io.micronaut.context.annotation.Requires
import io.micronaut.context.event.BeanCreatedEvent
import io.micronaut.context.event.BeanCreatedEventListener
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
import jakarta.inject.Named
import jakarta.inject.Singleton
import org.reactivestreams.Publisher
import reactor.core.Disposable
import reactor.core.publisher.Mono
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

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

    void 'a decorator that another listener returns in place of the pool is closed, and so is the pool'() {
        given:
        ApplicationContext context = ApplicationContext.run(
                'spec.name': 'H2ConnectionFactoryCloseSpec.wrapping',
                'r2dbc.datasources.default.url': 'r2dbc:pool:h2:mem:///closedb13'
        )
        ClosingDecorator decorator = (ClosingDecorator) context.getBean(ConnectionFactory, Qualifiers.byName('default'))
        ConnectionPool pool = (ConnectionPool) decorator.delegate

        expect: 'the decorator does not unwrap to the pool'
        !(decorator instanceof Wrapped)

        when:
        context.close()

        then:
        decorator.closed
        pool.isDisposed()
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
            new ClosingDecorator(event.bean)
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
