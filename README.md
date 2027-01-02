# potateh

A blocking HTTP/1 server for Scala 3, built for Scala Native and JVM.

## Highlights

- **Simple**: supply a `Request => Response` handler; potateh handles HTTP/1.0 and HTTP/1.1
  parsing, body framing and connection management.
- **Cross-platform**: one API on the JVM and Scala Native.
- **Streaming**: request and response bodies stream, including chunked encoding and trailers.
- **Robust**: bounded connections, configurable size limits and I/O timeouts.
- **Persistent connections**: keep-alive, ordered pipelining and graceful shutdown.
- **Pluggable execution**: platform threads by default, or bring your own executor, such as JVM virtual threads.
- **WebSockets**: blocking `receive` and `send` on the JVM and Scala Native ([usage](#websockets)).
- **TLS on the JVM**: supply an `SSLContext`-backed server socket factory.
- **Fast**: ~110k RPS with ~0.3 ms p99 latency on an M1 Pro laptop ([benchmarks](#benchmarks)).

Routing, authentication and HTTP/2 belong outside this core.

## Install

```scala
// Mill
mvn"ba.sake::potateh::0.7.0"
// sbt
"ba.sake" %%% "potateh" % "0.7.0"
// Scala CLI
//> using dep ba.sake::potateh::0.7.0
```

## Benchmarks

~110k RPS with ~0.3 ms p99 latency, on both the JVM and Scala Native.

Measured with `wrk` (16 threads, 16 keep-alive connections) against a plaintext `ok` response,
on an Apple M1 Pro (10 cores, 16 GB RAM, macOS) with Java 21. `wrk` runs on the same machine.

- [Microbenchmarks](benchmarks/micro/README.md): request and response head handling, headers and
  body transfer, on the JVM and Scala Native, with reference results.
- [HTTP benchmark](benchmarks/http/README.md): end-to-end throughput with `wrk` or `gcannon`, for
  comparing revisions and executors.

## Start a server

```scala
import ba.sake.potateh.*
import java.nio.charset.StandardCharsets.UTF_8

val server = Server.start() { _ =>
  Response(body = ResponseBody.bytes("hello".getBytes(UTF_8)))
}
println(server.address)
```

The server listens on `127.0.0.1:8080` by default. Try it with:

```sh
curl http://127.0.0.1:8080/
```

Call `server.stop()` when your application shuts down. It stops accepting new
connections and gives active exchanges time to finish before closing them.
There is no automatic shutdown hook.

## Configuration

Start from the defaults and use `withX` methods to create updated values:

```scala
import java.net.InetSocketAddress
import scala.concurrent.duration.*

val config = ServerConfig.Default
  .withBindAddress(new InetSocketAddress("127.0.0.1", 9000))
  .withMaxConnections(256)
  .withLimits(HttpLimits.Default.withMaxBodyBytes(Some(16L * 1024 * 1024)))
  .withTimeouts(HttpTimeouts.Default.withBodyReadTimeout(10.seconds))
```

Pass `config` to `Server.start(config)` in the example above.

On the JVM, supply an initialized `javax.net.ssl.SSLContext` with a server
certificate to enable TLS:

```scala
val config = ServerConfig.Default.withServerSocketFactory(() =>
  sslContext.getServerSocketFactory.createServerSocket()
)
```

The factory must return a fresh, unbound socket; the server binds and owns it.
TLS availability depends on the platform and provider; Scala Native does not
provide a built-in `SSLContext` implementation. Configure the context and its
certificate and trust settings in the application. The server speaks HTTP/1
only, so do not configure TLS ALPN to negotiate HTTP/2. TLS handshakes run on
connection workers and socket read timeouts apply to handshake reads.

| Setting | Default |
| --- | --- |
| Maximum connections | 128 |
| Listener backlog | 128 (subject to OS limits) |
| Maximum request body | 8 MiB |
| Idle keep-alive timeout | 15 seconds |
| Request-head deadline | 10 seconds |
| Body-read timeout | 30 seconds |
| Write timeout | Disabled |
| Shutdown grace | 5 seconds |

`HttpLimits` also bounds request lines, headers, chunks and trailers.
Use `withMaxBodyBytes(None)` to disable the body size limit.
Set `HttpTimeouts.Default.withWriteTimeout(30.seconds)` to limit blocked socket writes;
zero disables the timeout. Without it, a client that stops reading can hold a connection
and worker until the socket is closed.
`withOnError` replaces the default exchange-error reporting to stderr;
the callback runs on connection workers and should complete promptly.

Each connection runs as one task on an executor. The default uses platform
threads, one per connection. Idle keep-alive connections keep their worker and
connection slot, so raising `maxConnections` also raises potential thread and
memory use. Use `withExecutor(executor)` to supply your own, such as a JVM
virtual-thread executor; you own it and must shut it down separately. Queued
connections count toward `maxConnections`, and with a small fixed pool idle
connections can occupy every worker; see [architecture](ARCHITECTURE.md).

## Handlers and streaming

Handlers run synchronously and may execute concurrently across connections.
Requests on each connection are handled in order.

`ResponseBody.bytes` takes ownership of its array without copying it, so do not
modify the array after passing it in.

Read a request body through `request.body`, an `InputStream`. For streaming
responses, use `ResponseBody.Writer` with a synchronous `OutputStream => Unit`
callback. Body streams belong to their exchange: use them only inside the
handler or response writer. The server manages HTTP framing and connection
headers. A response writer may read the request body, for example to stream it
back with `request.body.transferTo(out)`; the connection stays reusable if it
reads the whole body. If the body is incomplete after the writer, the server
closes the connection after the response. For other response bodies, an
incomplete request body when the handler returns makes the response signal
connection closure.

The request exposes the raw target, its undecoded `rawPath` and `rawQuery` components,
and received headers. Both components are absent for asterisk and CONNECT authority
targets; an empty query is distinct from an absent query. For an absolute
request target, applications routing by authority must use the target URI's
authority instead of the `Host` header. Applications are responsible for
status-specific headers, such as `WWW-Authenticate` for a 401 response. A 426
response must include an `Upgrade` header listing acceptable protocols; the
server adds the required `Connection` option.

`Response.upgrade(protocol)(connection => ...)` switches protocols. The handler
gets the raw streams of the connection, which closes when it returns. HTTP
timeouts no longer apply; use `connection.setReadTimeout`. When the server
stops, `connection.input` ends and `connection.isStopping` is true.

For HEAD and 304 responses, the default empty body omits `Content-Length`.
To supply the corresponding GET or 200 representation's length, use
`ResponseBody.bytes` or a `ResponseBody.Writer` with a known length. The server
does not send the body for these responses; the handler must ensure that the
supplied length matches the representation.

## WebSockets

```scala
import ba.sake.potateh.*
import ba.sake.potateh.websocket.*

val server = Server.start() { request =>
  if (request.rawPath.contains("/ws")) {
    WebSocket.upgrade(request) { ws =>
      ws.foreach {
        case text: WebSocketMessage.Text     => ws.send("You said: " + text.value)
        case binary: WebSocketMessage.Binary => ws.send(binary.value)
      }
    }
  } else Response(404)
}
```

The handler runs on the connection's worker. `ws.receive()` waits for the next
message and returns `None` once the WebSocket is closed; `ws.foreach` loops over
it. Any thread may call `ws.send` and `ws.close`. Returning from the handler
closes the WebSocket.

`ws.close` waits for a send in progress, which is stuck when the client does not
read. `ws.abort` drops the connection at once, from any thread.

Pings are answered and closes confirmed while the handler is receiving. Each
WebSocket keeps its worker and its `maxConnections` slot, so raise that limit
and consider a virtual-thread executor for many connections.

| `WebSocketConfig` setting | Default |
| --- | --- |
| Maximum message | 1 MiB |
| Ping a silent client, then drop it, after | 30 seconds each |
| Wait for the client to confirm a close | 5 seconds |
| Subprotocols | None |

Browsers let any site open a WebSocket with the user's cookies. If you rely on
cookies, check the `Origin` header before calling `WebSocket.upgrade`.
Compression (`permessage-deflate`) is not supported.

## Development

Build and test with Java 21 and Deder 0.29.0 or newer. Native builds also need
clang and the Scala Native version pinned in `deder.pkl`.

```sh
deder exec -t compile
deder exec -t test
```

See [architecture](ARCHITECTURE.md) for execution and lifecycle details,
[conformance checks](conformance/README.md) for external checks and platform
limitations, and [planned improvements](TODO.md).
