package ba.sake.potateh

import java.io.OutputStream

import ba.sake.potateh.internal.ResponseHeadWriter
import org.openjdk.jmh.annotations.*

/** The response-head work Exchange does per response: validate, serialize, write to the connection buffer. */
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
    ResponseHeadWriter.prepareInto("GET", "HTTP/1.1", response, false, head)
    head.writeTo(sink)
    sink.count
  }

  /** As an adapter such as Sharaf does it: build the Headers from its own fields per response, then write. Header
    * validation, in Headers.from or in the writer, is all inside the measurement.
    */
  @Benchmark def buildAndWrite(): Long = {
    val built = response.withHeaders(Headers.from(fields))
    ResponseHeadWriter.prepareInto("GET", "HTTP/1.1", built, false, head)
    head.writeTo(sink)
    sink.count
  }

  /** As buildAndWrite, through Headers.unchecked: the writer's validation only. */
  @Benchmark def buildUncheckedAndWrite(): Long = {
    val built = response.withHeaders(Headers.unchecked(fields))
    ResponseHeadWriter.prepareInto("GET", "HTTP/1.1", built, false, head)
    head.writeTo(sink)
    sink.count
  }
}

final class CountingOutput extends OutputStream {
  var count = 0L

  override def write(value: Int): Unit = count += 1

  override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = count += length
}
