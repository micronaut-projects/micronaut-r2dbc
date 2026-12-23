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
import io.micronaut.core.order.Ordered;
import io.r2dbc.spi.ConnectionFactory;
import jakarta.inject.Singleton;

/**
 * Tells {@link ConnectionFactoryCloser} which bean instance the other {@link BeanCreatedEventListener} beans settled
 * on for a connection factory the module created, such as a decorator, so that destroying that instance closes it.
 *
 * @author graemerocher
 * @since 7.2.1
 */
@Singleton
@Internal
final class ConnectionFactoryOwnershipRecorder implements BeanCreatedEventListener<ConnectionFactory>, Ordered {

    private final ConnectionFactoryCloser closer;

    /**
     * @param closer The closer of this context
     */
    ConnectionFactoryOwnershipRecorder(ConnectionFactoryCloser closer) {
        this.closer = closer;
    }

    @Override
    public int getOrder() {
        // see the bean after the other listeners have decorated or replaced it
        return LOWEST_PRECEDENCE;
    }

    @Override
    public ConnectionFactory onCreated(BeanCreatedEvent<ConnectionFactory> event) {
        // measured here, in onCreated, where the closer measures it for the same bean
        closer.settled(event, ConnectionFactoryCloser.stackDepth());
        return event.getBean();
    }
}
