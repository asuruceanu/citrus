/*
 * Copyright the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.citrusframework.distribution.factory;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.Optional;
import java.util.Spliterators;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;

/**
 * Lets a JUnit run execute one {@link TestFactoryShard} of a {@code @TestFactory} method. JUnit loads this extension by
 * itself for runs prepared with {@link TestFactoryShard#configure}; in all other runs it does nothing.
 */
public final class TestFactoryShardExtension implements InvocationInterceptor {

    @Override
    @SuppressWarnings("unchecked") // JUnit accepts every supported kind of result, whatever the method declares.
    public <T> T interceptTestFactoryMethod(Invocation<T> invocation, ReflectiveInvocationContext<Method> invocationContext,
                                            ExtensionContext extensionContext) throws Throwable {
        T created = invocation.proceed();
        Optional<String> shard = extensionContext.getConfigurationParameter(TestFactoryShard.PARAMETER);
        return shard.isEmpty() || created == null ? created : (T) select(created, TestFactoryShard.parse(shard.get()));
    }

    /**
     * The nodes of {@code shard}, by name: machines can create them in another order, for example from a list of files,
     * and JUnit numbers them in this order. A result that is no test factory result is left for JUnit to reject. */
    static Object select(Object created, TestFactoryShard shard) {
        Stream<?> nodes = switch (created) {
            case DynamicNode node -> Stream.of(node);
            case Stream<?> stream -> stream;
            case Collection<?> collection -> collection.stream();
            case Iterable<?> iterable -> StreamSupport.stream(iterable.spliterator(), false);
            case Iterator<?> iterator -> StreamSupport.stream(Spliterators.spliteratorUnknownSize(iterator, 0), false);
            case Object[] array -> Arrays.stream(array);
            default -> null;
        };
        return nodes == null ? created
                : nodes.filter(node -> !(node instanceof DynamicNode dynamic) || shard.contains(dynamic.getDisplayName()))
                        .sorted(Comparator.comparing(node -> node instanceof DynamicNode dynamic ? dynamic.getDisplayName() : ""));
    }
}
