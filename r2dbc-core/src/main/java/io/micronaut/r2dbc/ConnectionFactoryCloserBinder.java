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
import io.micronaut.core.annotation.Internal;
import jakarta.inject.Singleton;

/**
 * Gives the {@link R2dbcConnectionFactoryBean} of a context, or a subclass that replaces it, the
 * {@link ConnectionFactoryCloser} of that context, before it creates any connection factory.
 *
 * @author graemerocher
 * @since 7.2.1
 */
@Singleton
@Internal
final class ConnectionFactoryCloserBinder implements BeanCreatedEventListener<R2dbcConnectionFactoryBean> {

    private final ConnectionFactoryCloser closer;

    /**
     * @param closer The closer of this context
     */
    ConnectionFactoryCloserBinder(ConnectionFactoryCloser closer) {
        this.closer = closer;
    }

    @Override
    public R2dbcConnectionFactoryBean onCreated(BeanCreatedEvent<R2dbcConnectionFactoryBean> event) {
        R2dbcConnectionFactoryBean factory = event.getBean();
        factory.closer = closer;
        return factory;
    }
}
