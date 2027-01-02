# Architecture

The same blocking HTTP/1 core runs on JVM and Scala Native. Applications supply
configuration and a synchronous `Request => Response` callback.

```mermaid
flowchart TD
    App["Application"] -->|"Server.start(config)(handle)"| API["Server<br/>bound address and stop()"]
    API --> Engine["BlockingServer<br/>admission and shutdown ownership"]

    subgraph Core["Shared JVM / Scala Native implementation"]
        Engine --> Accept["Accept thread<br/>ServerSocket"]
        Client["HTTP client"] <-->|"TCP"| Accept
        Accept -->|"admit within maxConnections"| Executor["Executor<br/>server default or caller-supplied"]
        Executor --> Worker["Connection task<br/>one task per connection"]
        Worker -->|"read next request head"| Parser["RequestHeadParser<br/>syntax, limits and framing"]
        Parser --> Exchange["Exchange<br/>one request / response lifetime"]
        Exchange --> Input["FixedLengthInputStream / ChunkedInputStream<br/>bounded request body and trailers"]
        Input --> Request["Request<br/>raw target, headers, body, addresses"]
        Exchange -->|"invoke with Request"| Handler["Application callback<br/>Request => Response"]
        Request -.-> Handler
        Handler --> Response["Response<br/>status, headers and body"]
        Response --> Writer["ResponseHeadWriter<br/>validate headers and select framing"]
        Writer --> Output["FixedLengthOutputStream / ChunkedOutputStream<br/>or connection-delimited output"]
        Output --> Socket["Buffered socket output"]
        Socket -->|"response bytes"| Client
        Engine --> Deadlines["WriteDeadlines<br/>one optional scheduler"]
        Deadlines -.->|"close socket on expired write"| Socket
        Exchange -->|"complete body and persistence allow reuse"| Worker
    end
```

## Execution and admission

Connections can run concurrently; exchanges on each connection run sequentially.
The default executor uses a cached platform-thread pool with no task queue.
`Server.start(config.withExecutor(executor))(handle)` accepts a caller-owned executor, including
a JVM virtual-thread executor. Supplied executors must execute tasks or reject by
throwing, rather than silently discarding them. Inline execution serves
connections on the accept thread.

Queued and running connections both count toward `maxConnections`; excess
connections and rejected submissions are closed. Idle persistent connections
retain both their worker and their admission slot, so a small fixed pool can
stall requests even below `maxConnections`. The listener backlog is a separate
OS queue, configured with `withBacklog` (default 128); the OS may cap or ignore
the requested size.

The normal request path reads a volatile server state and transitions the
connection atomically between `Queued`, `Idle`, `Active` and `Closed`. The
lifecycle mutex is used only for admission, shutdown transitions and waits, so
request handling does not serialize through one server-wide lock.

## Timeouts

The parser enforces an absolute request-head deadline. The initial deadline
starts when a connection task begins, so executor queue waiting is outside the
I/O timeout budget. Body reads use socket timeouts, while the optional
`WriteDeadlines` scheduler bounds individual socket writes. Handler computation
has no execution deadline.

## Exchanges and connection reuse

The exchange owns stream lifetimes and protocol decisions, including lazy
`100 Continue`, bodyless responses and connection reuse. A response writer may
still consume the request body, so for a writer reuse is decided after it runs:
a fully read body keeps the connection, and an incomplete one closes it after
the response without a `Connection: close`, which the head could not yet know.
For a waiting `Expect: 100-continue` client, `100 Continue` precedes such a
writer's head. Other responses with an incomplete body signal closure in their
head. Unread bodies are not drained; terminal framing failures also prevent
reuse.

## Protocol upgrades

`Response.upgrade` ends HTTP on a connection. The exchange checks that the
request offers the protocol and that its body is fully read, sends the 101 and
completes. The handler then runs on the same worker with the connection's
buffered input, so bytes sent right after the head are kept. The connection
keeps its admission slot, and the server closes the socket afterwards.

On shutdown the server ends the input of upgraded connections and leaves their
output open, so a handler blocked on input wakes up and can send a closing
message within the grace. TLS sockets that cannot be half-closed are closed.

WebSockets live in the `potateh.websocket` package, which uses only this public
API; the HTTP core does not depend on it. It buffers its own input; while more frames are buffered, replies
share a socket write, and a blocking read or a one-millisecond timer flushes
them. Received messages grow with the bytes that arrive rather than with the
announced length. The package has its own SHA-1 for the handshake, because Scala
Native's `MessageDigest` would make applications link OpenSSL.

## Errors

Application and cleanup exceptions caught during an exchange are reported through
`ServerConfig.onError` (default: print the stack trace to stderr). Transport
disconnects and response send/flush failures are ordinary connection closure and
are not reported. Reporting runs synchronously on the connection worker and may
run concurrently across connections. Nonfatal reporter exceptions are ignored.
Parser errors and failures outside the exchange are not delivered to this
callback.

Before commitment, exchange failure produces a 500 unless a body-read failure
already selected a protocol error; after commitment it closes the connection
without a second response.

The response-head writer validates every response field name and value while it
serializes them, so it is the one check that guards the wire. `Headers.from`
also validates eagerly, to report errors where fields are built. Adapters with
their own header model use `Headers.unchecked`, so an invalid field fails at
serialization, before commitment, as a 500.

## Shutdown

`Server.stop()` stops admission, closes idle/head-reading connections, allows
active exchanges the configured shutdown grace, then closes remaining sockets.
Closing a TLS socket waits for a write in progress, which never finishes if the
client does not read. So `stop()` closes sockets on virtual threads and aborts
those still blocked when the grace ends. Write timeouts abort right away.
Queued tasks are disabled, so delayed execution cannot dispatch a request after
shutdown. It waits for running connection tasks within the remaining budget,
shuts down its default executor and joins owned infrastructure threads. A supplied
executor remains caller-owned and usable after the server stops.
Applications own when to call it; there is no automatic shutdown hook.

## Code layout and scope

The public API is in `potateh/src/ba/sake/potateh`; connection, exchange and codec
implementation details are in its `internal` package. Applications may supply an
unbound TLS server socket through the listener factory; TLS configuration and
certificates belong to the application. Routing, authentication and application
formats belong outside this core.

## Public API evolution

Requests, responses, headers, writers and configuration use final classes with
private constructors and immutable update methods. They have no case-class
`copy`, extractors or `Product` API. Except for `Headers`, they use reference
equality.

For library changes, keep existing public factory and method signatures, including
parameter names and defaults. Add new settings through `withX` methods; adding a
defaulted parameter to an existing factory still changes its binary signature.
CI checks the JVM and Native artifacts against the last release with
[MiMa](https://github.com/lightbend-labs/mima) and fails on incompatible changes.
Native applications must be relinked when upgrading.

MiMa does not see source-only breaks. Keep the field names and shape of public
named tuples (`Headers.fields`, `WebSocket.CloseStatus`), and do not add cases to
`HttpVersion` or `WebSocketMessage` without treating it as a breaking change.

The design follows the [binary compatibility guide](https://github.com/jatcwang/binary-compatibility-guide):
private constructors and individual update methods reduce the public signatures
that depend on a model's full field list. Internal case classes remain implementation
details. Public return types are explicit.
