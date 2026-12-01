package ba.sake.potateh

import java.io.OutputStream
import java.util.concurrent.TimeUnit

import ba.sake.potateh.internal.ResponseHeadWriter
import microbench.*

/** The response-head work Exchange does per response: validate, serialize, write to the connection buffer. */
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
class ResponseHeadPrepareBenchmark {
  @Param(Array("arena_text", "typical_json", "many_headers"))
  var shape: String = ""
  private var response: Response = null
  private var fields: Vector[(name: String, value: String)] = Vector.empty
  private val sink = new CountingOutput
  private val head = new ResponseHeadWriter.HeadBuffer

  @Setup def prepare(): Unit = {
    response = shape match {
      case "arena_text" =>
        Response(headers = Headers("Content-Type" -> "text/plain"), body = ResponseBody.bytes("ok".getBytes))
      case "typical_json" =>
        Response(
          headers = Headers(
            "Content-Type" -> "application/json",
            "Cache-Control" -> "no-cache",
            "Content-Encoding" -> "gzip",
            "Vary" -> "Accept-Encoding"
          ),
          body = ResponseBody.bytes(new Array[Byte](1200))
        )
      case _ =>
        Response(headers = Headers.from((0 until 12).map(i => (name = s"X-Header-$i", value = s"value-$i")).toVector))
    }
    fields = response.headers.fields
  }

  @Benchmark def prepareAndWrite(): Long = {
    ResponseHeadWriter.prepareInto("GET", HttpVersion.Http11, response, false, head)
    head.writeTo(sink)
    sink.count
  }

  /** As an adapter such as Sharaf does it: build the Headers from its own fields per response, then write. Header
    * validation, in Headers.from or in the writer, is all inside the measurement.
    */
  @Benchmark def buildAndWrite(): Long = {
    val built = response.withHeaders(Headers.from(fields))
    ResponseHeadWriter.prepareInto("GET", HttpVersion.Http11, built, false, head)
    head.writeTo(sink)
    sink.count
  }

  private val arenaBody = "ok".getBytes
  private val arenaHeaders = Headers("Content-Type" -> "text/plain")

  /** A whole already-encoded response, built per request and written with its body, as a ResponseBody.bytes. */
  @Benchmark def bytesResponse(): Long = writeWithBody(
    Response(headers = arenaHeaders, body = ResponseBody.bytes(arenaBody))
  )

  /** As bytesResponse, through a Writer with a known length: the boxed Option and closure an adapter used to avoid a
    * copy.
    */
  @Benchmark def writerResponse(): Long = {
    val bytes = arenaBody
    writeWithBody(
      Response(headers = arenaHeaders, body = ResponseBody.Writer(Some(bytes.length.toLong))(out => out.write(bytes)))
    )
  }

  private def writeWithBody(response: Response): Long = {
    val plan = ResponseHeadWriter.prepareInto("GET", HttpVersion.Http11, response, false, head)
    head.writeTo(sink)
    ResponseHeadWriter.writeBody(sink, response.body, plan.framing)
    sink.count
  }

  /** As buildAndWrite, through Headers.unchecked: the writer's validation only. */
  @Benchmark def buildUncheckedAndWrite(): Long = {
    val built = response.withHeaders(Headers.unchecked(fields))
    ResponseHeadWriter.prepareInto("GET", HttpVersion.Http11, built, false, head)
    head.writeTo(sink)
    sink.count
  }
}

final class CountingOutput extends OutputStream {
  var count = 0L

  override def write(value: Int): Unit = count += 1

  override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = count += length
}
