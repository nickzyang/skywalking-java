# Camel Netty HTTP 3.18.x Plugin Design

## Goal

The `camel-netty-http-3.18.x-plugin` traces Apache Camel `camel-netty-http` consumers when they are used as HTTP servers.

The plugin is based on the optional `netty-http-4.1.x-plugin` because Camel's Netty HTTP component is built on top of Netty's HTTP pipeline. The additional design work is to bridge the tracing context from the Netty HTTP worker pipeline into Camel's `HttpServerChannelHandler`, so route execution and downstream calls can be connected to the incoming HTTP server span.

## Runtime Flow

For a Camel route such as:

```java
from("netty-http:http://0.0.0.0:8080/example")
    .to("direct:handler");
```

the request enters roughly this path:

```text
Netty channel
  -> HttpRequestDecoder
  -> SkyWalking Netty HTTP request tracing handler
  -> Camel HttpServerChannelHandler#channelRead0(...)
  -> Camel consumer / route processing
  -> HttpResponseEncoder
  -> SkyWalking Netty HTTP response tracing handler
```

The original Netty HTTP plugin can create and finish an HTTP entry span around the Netty pipeline. The Camel-specific gap is that Camel route processing happens after Netty decodes the request, and Camel may execute outside the active SkyWalking context left by the original Netty HTTP plugin.

## Gap In The Original Netty HTTP Plugin

The original optional Netty HTTP plugin follows this pattern on the server side:

1. Intercept Netty HTTP decoder setup.
2. Insert `NettyHttpRequestDecoderTracingHandler`.
3. Create an entry span when `HttpRequest` or `FullHttpRequest` is read.
4. Call `span.prepareForAsync()`.
5. Store the span on the Netty channel as `HTTP_SERVER_SPAN`.
6. Stop the span immediately in the current thread.
7. Finish the async span later when the HTTP response is written by `NettyHttpResponseEncoderTracingHandler`.

That lifecycle works for generic Netty HTTP tracing because the entry span is kept alive asynchronously until the response is written.

For Camel, this leaves a context propagation gap:

```text
Netty decoder creates HTTP entry span
  -> original plugin stops active context immediately
  -> Camel HttpServerChannelHandler#channelRead0 runs without active trace context
  -> Camel route work and downstream exit spans may not be children of the HTTP entry span
```

The missing part is not HTTP span creation or response completion. The missing part is carrying the request context from the Netty HTTP worker stage into Camel's consumer stage.

## Applied Bridge Mechanisms

This plugin applies three bridge mechanisms on top of the original Netty HTTP plugin design.

### 1. Keep The Entry Span Active Through Downstream Channel Read

The request tracing handler still creates the HTTP entry span in:

```text
NettyHttpRequestDecoderTracingHandler#createEntrySpan
```

but unlike the original plugin, it does not stop the span inside `createEntrySpan`.

Instead, `channelRead` calls:

```text
ctx.fireChannelRead(msg)
```

first, then stops the span after downstream handlers have received the request.

This means the Camel Netty HTTP server handler can run while the HTTP entry context is still active when it is invoked synchronously in the same Netty pipeline call chain.

### 2. Store A Context Snapshot On The Netty Channel

After the entry span is created, the plugin captures a SkyWalking `ContextSnapshot` and stores it in the Netty channel:

```text
AttributeKeys.CONTEXT_SNAPSHOT_ATTRIBUTE_KEY
```

This is needed because the Camel handler is a different instrumentation point from the Netty request decoder. The channel is the stable object shared by both stages.

The stored channel data is:

```text
HTTP_SERVER_SPAN                 -> async HTTP entry span
CONTEXT_SNAPSHOT_ATTRIBUTE_KEY   -> captured context for Camel bridge
HTTP_REQUEST_HEADER              -> headers for body collection in chunked requests
```

The entry span remains the authoritative server span and is still finished by the response tracing handler. The snapshot is only a propagation bridge.

### 3. Instrument Camel HttpServerChannelHandler

The plugin instruments:

```text
org.apache.camel.component.netty.http.handlers.HttpServerChannelHandler#channelRead0
```

with:

```text
CamelHttpServerChannelHandlerInstrumentation
CamelHttpServerChannelHandlerInterceptor
```

The interceptor reads the `ContextSnapshot` from the Netty channel and creates a local bridge span:

```text
NettyHttpToCamel/{HTTP_METHOD} {URI}
```

The bridge span has two jobs:

1. Attach Camel consumer processing to the HTTP entry context.
2. Provide an active local span while Camel hands the request into route processing.

If a SkyWalking context is already active in the current thread, the local span naturally becomes a child of the HTTP entry span. If the context is not active, the interceptor continues the captured snapshot before Camel route processing proceeds.

## Span Lifecycle

### Request Read

```text
NettyHttpRequestDecoderTracingHandler#channelRead
  -> create HTTP entry span
  -> prepareForAsync
  -> store HTTP_SERVER_SPAN on channel
  -> capture ContextSnapshot
  -> store snapshot on channel
  -> fireChannelRead to downstream handlers
```

### Camel Consumer Bridge

```text
CamelHttpServerChannelHandlerInterceptor#beforeMethod
  -> read ChannelHandlerContext from method argument 0
  -> read ContextSnapshot from channel attribute
  -> create local span NettyHttpToCamel/{method uri}
  -> continue snapshot if no context is active
```

The interceptor supports both request argument forms used by Camel Netty HTTP:

```text
io.netty.handler.codec.http.HttpRequest
org.apache.camel.component.netty.http.InboundStreamHttpRequest
```

For `InboundStreamHttpRequest`, it calls `getHttpRequest()` to recover the underlying Netty request and build the operation name.

### Camel Consumer Return

```text
CamelHttpServerChannelHandlerInterceptor#afterMethod
  -> stop local bridge span
```

The local bridge span is stored in a `ThreadLocal` for the duration of the intercepted `channelRead0` invocation. If Camel throws an exception through this method, the interceptor marks the local span as errored and logs the throwable.

### Response Write

```text
NettyHttpResponseEncoderTracingHandler#write
  -> read HTTP_SERVER_SPAN from channel
  -> set HTTP response status code
  -> mark error when status >= 400
  -> asyncFinish HTTP entry span
```

This part remains aligned with the original Netty HTTP plugin. The HTTP entry span duration covers the server request until the response is written.

## Comparison With Original Netty HTTP Plugin

| Area | Original `netty-http-4.1.x-plugin` | `camel-netty-http-3.18.x-plugin` |
| --- | --- | --- |
| HTTP entry span creation | Netty request decoder tracing handler | Same mechanism |
| HTTP response status and async finish | Netty response encoder tracing handler | Same mechanism |
| Active context during downstream `channelRead` | Entry span is stopped immediately after creation | Entry span is stopped after `ctx.fireChannelRead(msg)` |
| Cross-stage propagation | Server span stored on channel | Server span plus context snapshot stored on channel |
| Camel consumer instrumentation | Not present | Instruments `HttpServerChannelHandler#channelRead0` |
| Camel route parent context | Not guaranteed | Bridge local span continues or uses active HTTP context |
| Production diagnostics | Normal plugin logging only | Diagnostic `SW8_NETTY_CAMEL_DIAG` logs removed |

## Why Channel Attributes Are Used

The Netty `Channel` is shared by the decoder, Camel server handler, and response encoder in the request pipeline. It is therefore the lowest-risk object for passing tracing state between these stages.

The plugin does not use static maps for request state. Static maps would add cleanup risk and can leak memory under connection churn. Channel attributes follow Netty's lifecycle and match the existing design of the original Netty HTTP plugin.

## Error Handling

There are two error paths:

1. If downstream `ctx.fireChannelRead(msg)` throws, the request tracing handler marks the HTTP server span as errored, sets HTTP status `500`, stops the span if needed, and calls `asyncFinish`.
2. If Camel `channelRead0` throws through the interceptor, the Camel bridge local span is marked as errored and logs the throwable. The HTTP server span is still completed by the Netty response/error path.

## Design Constraints

This plugin is intended to be activated instead of the generic optional Netty HTTP plugin for Camel Netty HTTP server use cases. Activating both plugins may duplicate Netty pipeline instrumentation and create duplicate or confusing spans.

The plugin is scoped to Camel Netty HTTP 3.18.x. It assumes the following Camel class and method exist:

```text
org.apache.camel.component.netty.http.handlers.HttpServerChannelHandler#channelRead0
```

When upgrading Camel, verify this class and method in the target Camel source before extending the supported version range.

## Versioning And Runtime Compatibility

The plugin should be built against the same SkyWalking Java Agent source version as the runtime agent. For example, if the runtime agent is 9.5.0, build this module from the SkyWalking 9.5.0 source line after applying the plugin patch.

The plugin may be binary compatible across nearby agent versions when the SkyWalking plugin APIs it uses have not changed, but production artifacts should still be rebuilt per runtime agent version.
