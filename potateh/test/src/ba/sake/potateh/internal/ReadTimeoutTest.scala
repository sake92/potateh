package ba.sake.potateh.internal

import java.io.{ByteArrayInputStream, IOException, InputStream}
import java.nio.charset.StandardCharsets.US_ASCII

class ReadTimeoutTest extends munit.FunSuite {
  test("appliesBeforeAReadOnlyWhenTheValueChanges") {
    val calls = Vector.newBuilder[Int]
    val timeout = new ReadTimeout(calls += _)
    timeout.beforeRead()
    timeout.set(60000)
    timeout.beforeRead()
    timeout.beforeRead()
    timeout.set(30000)
    timeout.set(60000)
    timeout.beforeRead()
    timeout.set(30000)
    timeout.beforeRead()
    assertEquals(calls.result(), Vector(60000, 30000))
  }

  test("aFailedApplyIsRetried") {
    var calls = 0
    val timeout = new ReadTimeout(_ => {
      calls += 1
      if (calls == 1) throw new IOException("socket closed")
    })
    timeout.set(1000)
    intercept[IOException](timeout.beforeRead())
    timeout.beforeRead()
    timeout.beforeRead()
    assertEquals(calls, 2)
  }

  test("connectionInputPeeksWithoutRepeatingAnUnchangedTimeout") {
    val calls = Vector.newBuilder[Int]
    val input = new ConnectionInput(new ReadTimeout(calls += _), new ByteArrayInputStream("ab".getBytes))
    assertEquals(input.peek(5000), 'a'.toInt)
    assertEquals(input.read(), 'a'.toInt)
    assertEquals(input.peek(5000), 'b'.toInt)
    assertEquals(calls.result(), Vector(5000))
  }

  test("bufferedKeepAliveRequestsDoNotTouchTheSocketTimeout") {
    val get = "GET /baseline11?a=1&b=2 HTTP/1.1\r\nHost: localhost\r\n\r\n"
    val post = "POST /baseline11?a=1&b=2 HTTP/1.1\r\nHost: localhost\r\nContent-Length: 2\r\n\r\n20"
    val wire = ((get + post) * 50).getBytes(US_ASCII)
    val calls = Vector.newBuilder[Int]
    val timeout = new ReadTimeout(calls += _)
    // One source read delivers every request, as when the idle wait reads a pipelined batch.
    val input = new ConnectionInput(timeout, new ByteArrayInputStream(wire), wire.length)
    val body = new Array[Byte](2)
    var requests = 0
    while (input.peek(15000) != -1) {
      input.beginHeadDeadline(System.nanoTime() + 10000L * 1000000L)
      val head = RequestHeadParser.read(input).get
      input.clearHeadDeadline()
      if (head.method == "POST") {
        timeout.set(30000) // as Exchange does before every body read
        assertEquals(input.read(body, 0, 2), 2)
      }
      requests += 1
    }
    assertEquals(requests, 100)
    // The first idle wait, then the read that finds EOF.
    assertEquals(calls.result(), Vector(15000))
  }

  test("aBlockingReadUsesThePhaseTimeout") {
    val head = "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 2\r\n\r\n".getBytes(US_ASCII)
    val calls = Vector.newBuilder[Int]
    val timeout = new ReadTimeout(calls += _)
    // The head arrives in two reads and the body in a third.
    val input = new ConnectionInput(timeout, new Segments(head.take(10), head.drop(10), "20".getBytes(US_ASCII)))
    input.peek(15000)
    input.beginHeadDeadline(System.nanoTime() + 10000L * 1000000L)
    RequestHeadParser.read(input).get
    input.clearHeadDeadline()
    timeout.set(30000)
    val body = new Array[Byte](2)
    assertEquals(input.read(body, 0, 2), 2)
    val applied = calls.result()
    assertEquals(applied.size, 3)
    assertEquals(applied(0), 15000)
    assert(applied(1) > 9000 && applied(1) <= 10000, s"head read used ${applied(1)} ms")
    assertEquals(applied(2), 30000)
  }

  /** Returns one segment per read call. */
  private final class Segments(segments: Array[Byte]*) extends InputStream {
    private var index = 0

    override def read(): Int = throw new UnsupportedOperationException()

    override def read(bytes: Array[Byte], offset: Int, length: Int): Int = {
      if (index >= segments.length) -1
      else {
        val segment = segments(index)
        require(segment.length <= length)
        System.arraycopy(segment, 0, bytes, offset, segment.length)
        index += 1
        segment.length
      }
    }
  }

}
