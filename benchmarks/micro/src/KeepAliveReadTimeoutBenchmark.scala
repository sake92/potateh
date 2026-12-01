package ba.sake.potateh

import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.TimeUnit

import ba.sake.potateh.internal.{ConnectionInput, ReadTimeout, RequestHeadParser}
import microbench.*

/** The read-timeout work of one keep-alive request, as BlockingServer and Exchange do it: idle peek, head deadline,
  * head parse and, for POST, the body read timeout and body read. The timeouts go to a real loopback socket, so
  * `setSoTimeout` and its socket lock are measured; request bytes come from memory.
  */
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
class KeepAliveReadTimeoutBenchmark {
  // get: no body; post: a small body that arrives with the head, as in HttpArena's baseline
  @Param(Array("get", "post"))
  var shape: String = ""
  private var listener: ServerSocket = null
  private var client: Socket = null
  private var accepted: Socket = null
  private var readTimeout: ReadTimeout = null
  private var input: ConnectionInput = null
  private val body = new Array[Byte](2)
  private val idleMillis = 15000
  private val headNanos = 10000L * 1000000L
  private val bodyMillis = 30000

  @Setup def prepare(): Unit = {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    client = new Socket(InetAddress.getLoopbackAddress, listener.getLocalPort)
    accepted = listener.accept()
    val request = shape match {
      case "get" => "GET /baseline11?a=1&b=2 HTTP/1.1\r\nHost: localhost:8080\r\n\r\n"
      case _     => "POST /baseline11?a=1&b=2 HTTP/1.1\r\nHost: localhost:8080\r\nContent-Length: 2\r\n\r\n20"
    }
    // Exactly one buffer of whole requests, so every head is buffered and no read crosses a buffer boundary.
    val bytes = request.getBytes(US_ASCII)
    val capacity = bytes.length * 64
    readTimeout = ReadTimeout(accepted)
    input = new ConnectionInput(readTimeout, new RepeatingInput(bytes), capacity)
  }

  @TearDown def close(): Unit = {
    accepted.close()
    client.close()
    listener.close()
  }

  @Benchmark def request(): Int = {
    input.peek(idleMillis)
    input.beginHeadDeadline(System.nanoTime() + headNanos)
    val head = RequestHeadParser.read(input).get
    input.clearHeadDeadline()
    if (head.method == "POST") {
      readTimeout.set(bodyMillis)
      input.read(body, 0, body.length)
    } else head.headers.size
  }
}
