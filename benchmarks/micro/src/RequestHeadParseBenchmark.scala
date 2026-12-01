package ba.sake.potateh

import java.io.InputStream
import java.net.{InetAddress, InetSocketAddress}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.TimeUnit

import ba.sake.potateh.internal.{ConnectionInput, ReadTimeout, RequestHeadParser}
import microbench.*

/** Request-head parsing as the server does it: through ConnectionInput, with pipelined heads back to back. */
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
class RequestHeadParseBenchmark {
  // arena: the minimal pipelined request; browser: a realistic 8-header GET
  @Param(Array("arena", "browser"))
  var shape: String = ""
  private var input: ConnectionInput = null
  private val limits = HttpLimits.Default
  private val fields = new RequestHeadParser.FieldBuffer
  private var headers: Vector[(name: String, value: String)] = Vector.empty

  @Setup def prepare(): Unit = {
    val head = shape match {
      case "arena" => "GET /pipeline HTTP/1.1\r\nHost: localhost:8080\r\n\r\n"
      case _       =>
        "GET /api/items?id=42&sort=desc HTTP/1.1\r\nHost: example.com\r\n" +
          "User-Agent: Mozilla/5.0 (X11; Linux x86_64; rv:133.0) Gecko/20100101 Firefox/133.0\r\n" +
          "Accept: text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8\r\n" +
          "Accept-Language: en-US,en;q=0.5\r\nAccept-Encoding: gzip, deflate, br\r\n" +
          "Connection: keep-alive\r\nCookie: session=abc123; theme=dark\r\n\r\n"
    }
    input = new ConnectionInput(new ReadTimeout(_ => ()), new RepeatingInput(head.getBytes(US_ASCII)))
    headers = RequestHeadParser.read(input).get.headers
  }

  /** One full head: line reading, field split, target and Host validation, with the per-connection field buffer. */
  @Benchmark def parse(): Option[RequestHeadParser.RequestHead] = RequestHeadParser.read(input, limits, fields)

  /** As parse, then a Request with its raw path and query, as a router reads them. */
  @Benchmark def parseAndTarget(): Int = {
    val parsed = RequestHeadParser.read(input, limits, fields).get
    val request = {
      Request(parsed.method, parsed.target, HttpVersion.Http11, Headers.trusted(parsed.headers), body, address, address)
    }
    request.rawPath.fold(0)(_.length) + request.rawQuery.fold(0)(_.length)
  }

  private val address = new InetSocketAddress(InetAddress.getLoopbackAddress, 0)
  private val body = new RequestBody {
    override def trailers: Option[Headers] = None
    override def read(): Int = -1
  }

  /** The validation Exchange used to repeat on parsed headers, for reference against Headers.trusted. */
  @Benchmark def revalidate(): Headers = Headers.from(headers)
}

/** An endless stream of the same bytes. ByteArrayInputStream is synchronized and could not be read forever. */
final class RepeatingInput(bytes: Array[Byte]) extends InputStream {
  private var position = 0

  override def read(): Int = {
    val value = bytes(position) & 0xff
    position = (position + 1) % bytes.length
    value
  }

  override def read(target: Array[Byte], offset: Int, length: Int): Int = {
    var written = 0
    while (written < length) {
      val count = math.min(length - written, bytes.length - position)
      System.arraycopy(bytes, position, target, offset + written, count)
      written += count
      position = (position + count) % bytes.length
    }
    written
  }
}
