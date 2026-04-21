/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package org.apache.skywalking.apm.plugin.camel.netty.http;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpRequest;
import org.apache.camel.component.netty.http.InboundStreamHttpRequest;
import org.apache.skywalking.apm.agent.core.context.ContextManager;
import org.apache.skywalking.apm.agent.core.context.ContextSnapshot;
import org.apache.skywalking.apm.agent.core.context.trace.AbstractSpan;
import org.apache.skywalking.apm.agent.core.plugin.interceptor.enhance.EnhancedInstance;
import org.apache.skywalking.apm.agent.core.plugin.interceptor.enhance.InstanceMethodsAroundInterceptor;
import org.apache.skywalking.apm.agent.core.plugin.interceptor.enhance.MethodInterceptResult;
import org.apache.skywalking.apm.plugin.camel.netty.http.common.AttributeKeys;

import java.lang.reflect.Method;

public class CamelHttpServerChannelHandlerInterceptor implements InstanceMethodsAroundInterceptor {

    private static final ThreadLocal<AbstractSpan> LOCAL_SPAN = new ThreadLocal<>();

    @Override
    public void beforeMethod(EnhancedInstance objInst, Method method, Object[] allArguments, Class<?>[] argumentsTypes,
                             MethodInterceptResult result) {
        boolean active = ContextManager.isActive();
        ContextSnapshot snapshot = contextSnapshot(allArguments);
        boolean hasSnapshot = snapshot != null && snapshot.isValid();
        if (!active && !hasSnapshot) {
            return;
        }

        AbstractSpan span = ContextManager.createLocalSpan("NettyHttpToCamel/" + operationName(allArguments));
        if (!active) {
            ContextManager.continued(snapshot);
        }
        LOCAL_SPAN.set(span);
    }

    @Override
    public Object afterMethod(EnhancedInstance objInst, Method method, Object[] allArguments, Class<?>[] argumentsTypes,
                              Object ret) {
        AbstractSpan span = LOCAL_SPAN.get();
        if (span != null) {
            LOCAL_SPAN.remove();
            ContextManager.stopSpan(span);
        }
        return ret;
    }

    @Override
    public void handleMethodException(EnhancedInstance objInst, Method method, Object[] allArguments,
                                      Class<?>[] argumentsTypes, Throwable t) {
        AbstractSpan span = LOCAL_SPAN.get();
        if (span != null) {
            span.errorOccurred();
            span.log(t);
        }
    }

    private ContextSnapshot contextSnapshot(Object[] allArguments) {
        if (allArguments == null || allArguments.length < 1 || !(allArguments[0] instanceof ChannelHandlerContext)) {
            return null;
        }

        ChannelHandlerContext context = (ChannelHandlerContext) allArguments[0];
        return context.channel().attr(AttributeKeys.CONTEXT_SNAPSHOT_ATTRIBUTE_KEY).get();
    }

    private String operationName(Object[] allArguments) {
        HttpRequest request = httpRequest(allArguments);
        if (request == null) {
            return "UNKNOWN";
        }

        return request.method().name() + " " + request.uri();
    }

    private HttpRequest httpRequest(Object[] allArguments) {
        if (allArguments == null || allArguments.length < 2) {
            return null;
        }
        if (allArguments[1] instanceof HttpRequest) {
            return (HttpRequest) allArguments[1];
        }
        if (allArguments[1] instanceof InboundStreamHttpRequest) {
            return ((InboundStreamHttpRequest) allArguments[1]).getHttpRequest();
        }
        return null;
    }
}
