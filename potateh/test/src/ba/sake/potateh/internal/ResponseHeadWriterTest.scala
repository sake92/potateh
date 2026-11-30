package ba.sake.potateh.internal

import java.io.{ByteArrayOutputStream, IOException, OutputStream}
import java.nio.charset.StandardCharsets.ISO_8859_1

import ba.sake.potateh.*
import ResponseHeadWriter.*
import ResponseHeadWriter.Framing.*

/** Adapted from upstream ResponseHeadWriterTest for engine-owned framing. */
class ResponseHeadWriterTest extends munit.FunSuite {
  private val date = "Thu, 01 Jan 1970 00:00:00 GMT"

  private def text(bytes: Array[Byte]): String = new String(bytes, ISO_8859_1)

  private def prepared(
      body: ResponseBody,
      method: String = "GET",
      version: HttpVersion = HttpVersion.Http11,
      status: Int = 200
  ) = {
    prepare(
      method,
      version,
      Response(status, Headers("Date" -> date), body),
      false
    )
  }

  test("serializes status and ordered repeated fields without flattening") {
    val response = Response(
      201,
      Headers("Date" -> date, "Set-Cookie" -> "a=1", "Set-Cookie" -> "b=2"),
      ResponseBody.bytes(Array[Byte](42))
    )
    assertEquals(
      text(prepare("GET", HttpVersion.Http11, response, false).bytes),
      "HTTP/1.1 201 Created\r\nDate: " + date + "\r\nSet-Cookie: a=1\r\nSet-Cookie: b=2\r\nContent-Length: 1\r\n\r\n"
    )
  }
  test("status lines carry the standard reason phrase, or an empty one") {
    def statusLine(response: Response): String = {
      text(prepare("GET", HttpVersion.Http11, response, false).bytes).takeWhile(_ != '\r')
    }
    assertEquals(statusLine(Response(HttpStatus.Ok)), "HTTP/1.1 200 OK")
    assertEquals(statusLine(Response(HttpStatus.TooManyRequests)), "HTTP/1.1 429 Too Many Requests")
    assertEquals(
      statusLine(Response(HttpStatus.UpgradeRequired, Headers("Upgrade" -> "h2c"))),
      "HTTP/1.1 426 Upgrade Required"
    )
    assertEquals(statusLine(Response(299)), "HTTP/1.1 299 ")
    assertEquals(statusLine(Response(599)), "HTTP/1.1 599 ")
  }

  test("serializes all permitted Latin-1 field bytes") {
    val value = "\t" + (128 to 255).map(_.toChar).mkString
    val response = Response(headers = Headers("Date" -> date, "X-Bytes" -> value))
    val expected = s"HTTP/1.1 200 OK\r\nDate: $date\r\nX-Bytes: $value\r\nContent-Length: 0\r\n\r\n"
    assertEquals(
      prepare("GET", HttpVersion.Http11, response, false).bytes.toSeq,
      expected.getBytes(ISO_8859_1).toSeq
    )
  }
  test("preserves application header order before managed chunked and connection fields") {
    val headers = Headers("Set-Cookie" -> "a=1", "Date" -> date, "Set-Cookie" -> "b=2")
    val response = Response(200, headers, ResponseBody.Writer()(_ => ()))
    val result = prepare("GET", HttpVersion.Http11, response, true)
    assertEquals(
      text(result.bytes),
      "HTTP/1.1 200 OK\r\nSet-Cookie: a=1\r\nDate: " + date +
        "\r\nSet-Cookie: b=2\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
    )
    assertEquals(response.headers, headers)
  }
  test("selects fixed chunked and HTTP10 close-delimited framing") {
    assertEquals(prepared(ResponseBody.Empty).framing, FixedLength(0))
    assertEquals(
      prepared(ResponseBody.bytes(Array[Byte](1, 2))).framing,
      FixedLength(2)
    )
    val writer = ResponseBody.Writer()(_ => ())
    assertEquals(prepared(writer).framing, Chunked)
    val old = prepared(writer, version = HttpVersion.Http10)
    assertEquals(old.framing, CloseDelimited)
    assert(old.closes)
    assert(!text(old.bytes).contains("Transfer-Encoding"))
    assert(text(old.bytes).contains("Connection: close\r\n"))
  }
  test("HEAD and bodyless statuses suppress writers and override framing") {
    var called = false
    val writer = ResponseBody.Writer(Some(4))(_ => called = true)
    for (
      (method, status) <- List(
        ("HEAD", 200),
        ("GET", 204),
        ("GET", 205),
        ("GET", 304)
      )
    ) {
      val result = prepared(writer, method, status = status)
      assertEquals(result.framing, NoBody)
      val sink = new ByteArrayOutputStream()
      writeBody(sink, writer, result.framing)
      assertEquals(sink.size(), 0)
      assert(!called)
      if (status == 204) assert(!text(result.bytes).contains("Content-Length"))
      else if (status == 205) {
        assert(text(result.bytes).contains("Content-Length: 0\r\n"))
      } else assert(text(result.bytes).contains("Content-Length: 4\r\n"))
    }
  }
  test("HEAD and 304 only report an explicitly supplied representation length") {
    for ((method, status) <- List(("HEAD", 200), ("GET", 304))) {
      val empty = text(prepared(ResponseBody.Empty, method, status = status).bytes)
      assert(!empty.contains("Content-Length:"))
      val unknown = text(prepared(ResponseBody.Writer()(_ => ()), method, status = status).bytes)
      assert(!unknown.contains("Content-Length:"))
      val zero = text(prepared(ResponseBody.bytes(Array.emptyByteArray), method, status = status).bytes)
      assert(zero.contains("Content-Length: 0\r\n"))
      val known = text(prepared(ResponseBody.Writer(Some(7))(_ => ()), method, status = status).bytes)
      assert(known.contains("Content-Length: 7\r\n"))
    }
    assert(text(prepared(ResponseBody.Empty).bytes).contains("Content-Length: 0\r\n"))
  }
  test("requires valid upgrade protocols for 426 and manages the connection option") {
    val response = Response(426, Headers("Upgrade" -> "HTTP/2.0, websocket"))
    val persistent = text(prepare("GET", HttpVersion.Http11, response, false).bytes)
    assert(persistent.contains("Upgrade: HTTP/2.0, websocket\r\n"))
    assert(persistent.contains("Connection: upgrade\r\n"))
    val closing = text(prepare("GET", HttpVersion.Http11, response, true).bytes)
    assert(closing.contains("Connection: close, upgrade\r\n"))
    val old = text(prepare("GET", HttpVersion.Http10, response, false).bytes)
    assert(old.contains("Connection: keep-alive, upgrade\r\n"))
    for (value <- List("", ",,", "HTTP/", "/2", "HTTP/2/3", "bad protocol")) {
      intercept[IllegalArgumentException](
        prepare("GET", HttpVersion.Http11, Response(426, Headers("Upgrade" -> value)), false)
      )
    }
    intercept[IllegalArgumentException](prepare("GET", HttpVersion.Http11, Response(426), false))
  }
  test(
    "rejects conflicts, response splitting, informational responses and tunnels before emission"
  ) {
    for (
      name <- List(
        "Content-Length",
        "Transfer-Encoding",
        "Connection",
        "Upgrade",
        "Trailer",
        "Keep-Alive"
      )
    ) {
      for (variant <- List(name, name.toLowerCase, name.toUpperCase)) {
        intercept[IllegalArgumentException](
          prepare(
            "GET",
            HttpVersion.Http11,
            Response(headers = Headers(variant -> "x")),
            false
          )
        )
      }
    }
    for (
      (name, value) <- List(
        "Bad\r\nInjected" -> "x",
        "Bad name" -> "x",
        "" -> "x",
        "X" -> "x\r\nInjected: y",
        "X" -> "x\u0000",
        "X" -> "x\u007f",
        "X" -> "x\u0100"
      )
    ) {
      intercept[IllegalArgumentException](Headers(name -> value))
      intercept[IllegalArgumentException](
        prepare("GET", HttpVersion.Http11, Response(headers = Headers.unchecked(Vector(name -> value))), false)
      )
    }
    for (status <- List(99, 100, 101, 199, 600)) {
      intercept[IllegalArgumentException](
        prepared(ResponseBody.Empty, status = status)
      )
    }
    intercept[IllegalArgumentException](
      prepared(ResponseBody.Empty, method = "CONNECT")
    )
  }
  test(
    "enforces writer length underflow overflow and terminal stream failure"
  ) {
    for (actual <- List(1, 3)) {
      val sink = new ByteArrayOutputStream()
      val body = {
        ResponseBody.Writer(Some(2))(out => out.write(new Array[Byte](actual)))
      }
      intercept[IOException](writeBody(sink, body, FixedLength(2)))
    }
    var escaped: Option[OutputStream] = None
    val sink = new ByteArrayOutputStream()
    val body = ResponseBody.Writer(Some(2)) { out =>
      escaped = Some(out)
      out.write(Array[Byte](1, 2))
    }
    writeBody(sink, body, FixedLength(2))
    escaped.foreach(out => intercept[IOException](out.write(3)))
    assertEquals(sink.toByteArray.toSeq, Seq[Byte](1, 2))
  }
  test("adds Date and preserves supplied Date") {
    assert(
      text(prepare("GET", HttpVersion.Http11, Response(), false).bytes).matches(
        "(?s).*Date: [A-Z][a-z]{2}, [0-9]{2} [A-Z][a-z]{2} [0-9]{4} [0-9]{2}:[0-9]{2}:[0-9]{2} GMT\r\n.*"
      )
    )
    assert(
      text(prepared(ResponseBody.Empty).bytes)
        .contains("Date: " + date + "\r\n")
    )
  }
  test("formats UTC dates across calendar boundaries") {
    val cases = List(
      -62135596800000L -> "Mon, 01 Jan 0001 00:00:00 GMT",
      -1L -> "Wed, 31 Dec 1969 23:59:59 GMT",
      0L -> "Thu, 01 Jan 1970 00:00:00 GMT",
      951827696000L -> "Tue, 29 Feb 2000 12:34:56 GMT",
      -2203891200000L -> "Thu, 01 Mar 1900 00:00:00 GMT",
      4107542400000L -> "Mon, 01 Mar 2100 00:00:00 GMT",
      253402300799999L -> "Fri, 31 Dec 9999 23:59:59 GMT"
    )
    cases.foreach { case (millis, expected) =>
      assertEquals(httpDate(millis), expected)
    }
    intercept[IllegalArgumentException](httpDate(Long.MinValue))
    intercept[IllegalArgumentException](httpDate(Long.MaxValue))
  }

  test(
    "failing chunked writers do not emit completion and escaped streams are invalid"
  ) {
    val sink = new ByteArrayOutputStream
    var escaped: Option[OutputStream] = None
    val body = ResponseBody.Writer() { out =>
      escaped = Some(out)
      out.write('x')
      throw new IllegalStateException("writer failed")
    }
    intercept[IllegalStateException](writeBody(sink, body, Chunked))
    assertEquals(text(sink.toByteArray), "1\r\nx\r\n")
    escaped.foreach(out => intercept[IOException](out.write('y')))
  }

  test("a reused head buffer holds only the latest head and survives a failed preparation") {
    val buffer = new HeadBuffer
    def written(): String = {
      val out = new ByteArrayOutputStream
      buffer.writeTo(out)
      text(out.toByteArray)
    }
    val large = Response(headers = Headers("Date" -> date, "X-Large" -> ("v" * 20000)))
    prepareInto("GET", HttpVersion.Http11, large, false, buffer)
    assert(written().contains("X-Large: " + ("v" * 20000) + "\r\n"))
    val sized = {
      Response(headers = Headers("Date" -> date), body = ResponseBody.bytes(new Array[Byte](1234567890 % 100000)))
    }
    val plan = prepareInto("GET", HttpVersion.Http11, sized, false, buffer)
    assertEquals(plan, Plan(FixedLength(67890), false))
    assertEquals(written(), "HTTP/1.1 200 OK\r\nDate: " + date + "\r\nContent-Length: 67890\r\n\r\n")
    intercept[IllegalArgumentException] {
      prepareInto("GET", HttpVersion.Http11, Response(headers = Headers("Content-Length" -> "1")), false, buffer)
    }
    val empty = prepareInto("GET", HttpVersion.Http10, Response(headers = Headers("Date" -> date)), true, buffer)
    assertEquals(empty, Plan(FixedLength(0), true))
    assertEquals(written(), "HTTP/1.0 200 OK\r\nDate: " + date + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
  }

  test("writes content lengths and statuses without changing their digits") {
    for (length <- List(0L, 7L, 10L, 99L, 100L, 4096L, Int.MaxValue.toLong + 1, Long.MaxValue)) {
      val response = Response(
        599,
        Headers("Date" -> date),
        ResponseBody.Writer(Some(length))(_ => ())
      )
      assertEquals(
        text(prepare("GET", HttpVersion.Http11, response, false).bytes),
        s"HTTP/1.1 599 \r\nDate: $date\r\nContent-Length: $length\r\n\r\n"
      )
    }
  }
}
