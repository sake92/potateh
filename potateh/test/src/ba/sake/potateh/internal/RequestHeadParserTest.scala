package ba.sake.potateh.internal

import java.io.{BufferedInputStream, ByteArrayInputStream, IOException, InputStream}
import java.nio.charset.StandardCharsets.ISO_8859_1

import ba.sake.potateh.{HttpLimits, HttpVersion}
import RequestHeadParser._

class RequestHeadParserTest extends munit.FunSuite {
  test("parsesMetadataAndRepeatedFields") {
    val head = parse(
      "CuStOm /a%2Fb?q=x HTTP/1.1\r\nhOsT: example.org\r\n" +
        "X-Value:\t one  two \t\r\nx-value: caf\u00e9\r\nEmpty:\r\n\r\n"
    )
    assertEquals(head.method, "CuStOm")
    assertEquals(head.target, "/a%2Fb?q=x")
    assertEquals(head.version, HttpVersion.Http11)
    assertEquals(
      head.headers,
      Vector(
        "hOsT" -> "example.org",
        "X-Value" -> "one  two",
        "x-value" -> "caf\u00e9",
        "Empty" -> ""
      )
    )
    assertEquals(head.framing, NoBody)
  }

  test("acceptsRequestTargetForms") {
    val requests = List(
      "GET / HTTP/1.0",
      "GET //double/path?x=%20 HTTP/1.1",
      "GET http://example.org/a%2Fb?q=2 HTTP/1.1",
      "CONNECT example.org:443 HTTP/1.1",
      "CONNECT [::1]:443 HTTP/1.1",
      "OPTIONS * HTTP/1.1"
    )
    requests.foreach { line =>
      val head = parse(line + "\r\nHost: [::1]:8080\r\n\r\n")
      assertEquals(head.target, line.split(" ")(1))
    }
    assertEquals(parse("GET / HTTP/1.0\r\n\r\n").framing, NoBody)
    assertEquals(parse("OPTIONS * HTTP/1.1\r\nHost:\r\n\r\n").framing, NoBody)
  }

  test("HTTP/1.1 origin-form requests require a nonempty Host") {
    rejected("GET / HTTP/1.1\r\nHost:\r\n\r\n", 400)
    rejected("GET /items?q=x HTTP/1.1\r\nHost: \t\r\n\r\n", 400)
    val absolute = parse("GET http://example.org/items HTTP/1.1\r\nHost:\r\n\r\n")
    assertEquals(absolute.target, "http://example.org/items")
  }

  test("accepts registered names in Host and request target authorities") {
    for (host <- List("foo_bar", "%65xample.org", "a!$&'()*+,;=~b")) {
      assertEquals(parse(s"GET / HTTP/1.1\r\nHost: $host:8080\r\n\r\n").headers.head.value, s"$host:8080")
      val absolute = s"http://$host:8080/path"
      assertEquals(parse(s"GET $absolute HTTP/1.1\r\nHost: x\r\n\r\n").target, absolute)
      val authority = s"$host:443"
      assertEquals(parse(s"CONNECT $authority HTTP/1.1\r\nHost: x\r\n\r\n").target, authority)
    }
    val longHost = "a" * 4000
    assertEquals(parse(s"GET / HTTP/1.1\r\nHost: $longHost\r\n\r\n").headers.head.value, longHost)
  }

  test("rejects malformed registered name authorities") {
    for (
      authority <- List(
        "bad%2",
        "bad%GG",
        "host:abc",
        "host:1:2",
        "user@foo_bar",
        ":80",
        "[not-ip]:80",
        "foo_bar:999999999999999999999"
      )
    ) {
      rejected(s"GET / HTTP/1.1\r\nHost: $authority\r\n\r\n", 400)
      rejected(s"GET http://$authority/path HTTP/1.1\r\nHost: x\r\n\r\n", 400)
      rejected(s"CONNECT $authority HTTP/1.1\r\nHost: x\r\n\r\n", 400)
    }
  }

  test("rejectsMalformedRequestLines") {
    List(
      "GET  / HTTP/1.1",
      "GET /  HTTP/1.1",
      " GET / HTTP/1.1",
      "GET / HTTP/1.1 ",
      "GET\t/ HTTP/1.1",
      "G(ET / HTTP/1.1",
      "GET /bad\tpath HTTP/1.1",
      "GET /bad\u0000path HTTP/1.1",
      "GET /caf\u00e9 HTTP/1.1",
      "GET /bad%2 HTTP/1.1",
      "GET /a#fragment HTTP/1.1",
      "GET relative HTTP/1.1",
      "GET * HTTP/1.1",
      "CONNECT /path HTTP/1.1",
      "CONNECT host HTTP/1.1",
      "CONNECT host:443/path HTTP/1.1",
      "GET http://user@host/path HTTP/1.1",
      "GET / HTTP/1.10",
      "GET / http/1.1",
      "GET /",
      "",
      "GET / HTTP/1.1\nHost: x",
      "GET / HTTP/1.1\rX"
    ).foreach(line => rejected(line + "\r\nHost: example.org\r\n\r\n", 400))
    rejected("GET / HTTP/2.0\r\n\r\n", 505)
  }

  test("preserves request target validation for common and unusual paths") {
    val accepted = List("/", "//double/path", "/a-b_c.~/?x=1&y=2", "/a?b?c", "/a%2Fb?q=x%2By")
    accepted.foreach { target =>
      assertEquals(parse(s"GET $target HTTP/1.1\r\nHost: example.org:8080\r\n\r\n").target, target)
    }
    List("/a%", "/a%2", "/a%GG", "/a#b", "/a|b", "/a[b]").foreach { target =>
      rejected(s"GET $target HTTP/1.1\r\nHost: example.org:8080\r\n\r\n", 400)
    }
    rejected("CONNECT /a HTTP/1.1\r\nHost: example.org\r\n\r\n", 400)
  }

  test("preserves Host validation across common and unusual authorities") {
    val accepted = List(
      "localhost",
      "localhost:8080",
      "example.org:0",
      "a-b.example:65535",
      "foo_bar",
      "%65xample.org",
      "[::1]:443"
    )
    accepted.foreach { host =>
      assertEquals(parse(s"GET / HTTP/1.1\r\nHost: $host\r\n\r\n").headers.head.value, host)
    }
    List(
      "host:abc",
      "host:1:2",
      "host:2147483648",
      "user@host",
      "host/path",
      "host?query",
      "host#fragment",
      "bad%2",
      "[not-ip]:80"
    ).foreach { host =>
      rejected(s"GET / HTTP/1.1\r\nHost: $host\r\n\r\n", 400)
    }
  }

  test("acceptsOneLeadingCrlfAndHigherHttp1MinorVersions") {
    for (minor <- 2 to 9) {
      val head = parse(s"\r\nGET / HTTP/1.$minor\r\nHost: x\r\n\r\n")
      assertEquals(head.version, HttpVersion.Http11)
    }
    rejected("\r\n\r\nGET / HTTP/1.1\r\nHost: x\r\n\r\n", 400)
    rejected("\rXGET / HTTP/1.1\r\nHost: x\r\n\r\n", 400)
    rejected("GET / HTTP/1.2\r\n\r\n", 400)
  }

  test("rejectsMalformedHeadersAndHost") {
    List(
      "",
      "Host: x\r\nHost: x\r\n",
      "Host: x\r\nhost: y\r\n",
      "Host : x\r\n",
      " Host: x\r\n",
      "Host: x\r\n\tfolded\r\n",
      "Host: x\r\nNoColon\r\n",
      "Host: x\r\n: empty-name\r\n",
      "Host: x\r\nBad(name): value\r\n",
      "Host: x\r\nX: bad\u0000value\r\n",
      "Host: x\r\nX: bad\u007fvalue\r\n",
      "Host: x\r\nX: bad\u000bvalue\r\n",
      "Host: x\nX: y\r\n",
      "Host: x\rX: y\r\n",
      "Host: user@host\r\n",
      "Host: host/path\r\n",
      "Host: host?query\r\n",
      "Host: host#fragment\r\n",
      "Host: a b\r\n"
    ).foreach(fields => rejected("GET / HTTP/1.1\r\n" + fields + "\r\n", 400))
    rejected("GET / HTTP/1.0\r\nHost: x\r\nHost: x\r\n\r\n", 400)
  }

  test("distinguishesOversizedMethodFromOversizedTarget") {
    rejected(("A" * 9000) + " / HTTP/1.1\r\nHost: x\r\n\r\n", 501)
    rejected("GET /" + ("a" * 9000) + " HTTP/1.1\r\nHost: x\r\n\r\n", 414)
  }

  test("selectsFixedLengthOrNoBody") {
    assertEquals(parse(request("", "POST")).framing, NoBody)
    List("0" -> 0L, "0042" -> 42L, "9223372036854775807" -> Long.MaxValue)
      .foreach { case (wire, length) =>
        assertEquals(
          parse(request("cOnTeNt-LeNgTh:\t" + wire + " \r\n")).framing,
          FixedLength(length)
        )
      }
    assertEquals(
      parse("GET / HTTP/1.0\r\nContent-Length: 3\r\n\r\n").framing,
      FixedLength(3)
    )
    // Request method does not override request-body framing, including HEAD.
    assertEquals(
      parse(request("Content-Length: 7\r\n", "HEAD")).framing,
      FixedLength(7)
    )
  }

  test("rejectsInvalidOrRepeatedLengths") {
    List(
      "",
      "+1",
      "-1",
      "1 2",
      "1\t2",
      "1.0",
      "0x10",
      "1,1",
      "1, 2",
      "9223372036854775808",
      "999999999999999999999999999999"
    ).foreach { value =>
      rejected(request("Content-Length: " + value + "\r\n"), 400)
    }
    rejected(request("Content-Length: 2\r\ncontent-length: 2\r\n"), 400)
    rejected(request("Content-Length: 2\r\ncontent-length: 3\r\n"), 400)
  }

  test("validatesTransferEncoding") {
    assertEquals(
      parse(request("Transfer-Encoding: ChUnKeD\r\n")).framing,
      Chunked
    )
    List(
      "",
      "identity",
      "gzip",
      "chunked, gzip",
      "chunked, chunked",
      "chunked;foo=bar"
    ).foreach { value =>
      rejected(request("Transfer-Encoding: " + value + "\r\n"), 400)
    }
    rejected(request("Transfer-Encoding: gzip, chunked\r\n"), 501)
    rejected(
      request("Transfer-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n"),
      501
    )
    rejected(
      request("Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n"),
      400
    )
    rejected(
      request("Content-Length: 0\r\nTransfer-Encoding: chunked\r\n"),
      400
    )
    rejected("POST / HTTP/1.0\r\nTransfer-Encoding: chunked\r\n\r\n", 400)
  }

  test("acceptsBoundedEmptyTransferCodingElements") {
    for (value <- List(",chunked", "chunked,", ", ,chunked, ,", ",,,,,,,,chunked")) {
      assertEquals(parse(request("Transfer-Encoding: " + value + "\r\n")).framing, Chunked)
    }
    assertEquals(
      parse(request("Transfer-Encoding: ,\r\nTransfer-Encoding: chunked,\r\n")).framing,
      Chunked
    )
    rejected(request("Transfer-Encoding: ,,,,,,,,,chunked\r\n"), 400)
    rejected(request("Transfer-Encoding: ,,,,\r\nTransfer-Encoding: ,,,,chunked\r\n"), 400)
    rejected(request("Transfer-Encoding: , ,\r\n"), 400)
    rejected(request("Content-Length: 0\r\nTransfer-Encoding: ,\r\n"), 400)
    rejected(request("Transfer-Encoding: chunked,,chunked\r\n"), 400)
    rejected(request("Transfer-Encoding: chunked,,gzip\r\n"), 400)
  }

  test("enforcesLimitsAtBoundaries") {
    val wire = "GET / HTTP/1.1\r\nHost: x\r\nX: y\r\n\r\n"
    val limits = HttpLimits.Default
      .withMaxRequestLineBytes(14)
      .withMaxHeaderLineBytes(7)
      .withMaxHeaderSectionBytes(17)
      .withMaxHeaderCount(2)
    assertEquals(parse(wire, limits).framing, NoBody)
    rejected(wire, 414, limits.withMaxRequestLineBytes(13))
    rejected(wire, 431, limits.withMaxHeaderLineBytes(6))
    rejected(wire, 431, limits.withMaxHeaderSectionBytes(16))
    rejected(wire, 431, limits.withMaxHeaderCount(1))
    val emptyHeaders = HttpLimits.Default.withMaxHeaderLineBytes(1).withMaxHeaderSectionBytes(2).withMaxHeaderCount(0)
    assertEquals(parse("GET / HTTP/1.0\r\n\r\n", emptyHeaders).framing, NoBody)
    rejected("GET / HTTP/1.0\r\nX: y\r\n\r\n", 431, emptyHeaders)
    // Also check the shipped defaults, not only injected small limits.
    rejected(request("X: " + ("a" * 8190) + "\r\n"), 431)
    rejected(request("X: y\r\n" * 100), 431) // Host is one field too.
    rejected(request(("X: " + ("a" * 8000) + "\r\n") * 9), 431)
    rejected("GET /" + ("a" * 8192) + " HTTP/1.1\r\nHost: x\r\n\r\n", 414)
  }

  test("distinguishesCleanEofFromTruncation") {
    assertEquals(read(stream("")), None)
    val complete = request("Content-Length: 2\r\n")
    (1 until complete.length).foreach { end =>
      rejected(complete.substring(0, end), 400)
    }
  }

  test("propagatesInputFailure") {
    val failure = new IOException("source failed")
    val input = new InputStream {
      private var remaining = 8
      override def read(): Int = {
        if (remaining == 0) throw failure
        remaining -= 1
        'G'.toInt
      }
    }
    try {
      read(input)
      fail("Expected source failure")
    } catch { case actual: IOException => assert(actual eq failure) }
  }

  test("preservesBodiesAndFollowingRequests") {
    val second = "GET /next HTTP/1.0\r\n\r\n"
    val input = {
      stream(request("Content-Length: 4\r\n", "POST") + "body" + second)
    }
    assertEquals(read(input).get.framing, FixedLength(4))
    assertEquals(
      new String(Array.fill[Byte](4)(input.read().toByte), ISO_8859_1),
      "body"
    )
    assertEquals(read(input).get.target, "/next")
    assertEquals(read(input), None)

    val chunked = {
      stream(request("Transfer-Encoding: chunked\r\n") + "0\r\n\r\n" + second)
    }
    assertEquals(read(chunked).get.framing, Chunked)
    assertEquals(chunked.read(), '0'.toInt)

    val pipeline = stream(second + second)
    assertEquals(read(pipeline).get.target, "/next")
    assertEquals(read(pipeline).get.target, "/next")
    assertEquals(read(pipeline), None)
  }

  test("connectionInputFastPathMatchesTheByteLoopAtEveryLineEdge") {
    val limits = HttpLimits.Default.withMaxRequestLineBytes(20).withMaxHeaderLineBytes(12)
    val requestLines = List("GET / HTTP/1.1", "GET /" + ("a" * 6) + " HTTP/1.1", "GET /" + ("a" * 7) + " HTTP/1.1")
    val fieldLines = List("X: " + ("v" * 9), "X: " + ("v" * 10), "X:\u00ff\u0080", "X: a\u007fb", "X: a\tb ")
    val endings = List("\r\n", "\n", "\r", "\rx", "")
    for {
      requestLine <- requestLines
      field <- fieldLines
      ending <- endings
    } {
      outcomes(requestLine + "\r\nHost: h\r\n" + field + ending + "\r\n", limits)
      outcomes(requestLine + ending + "Host: h\r\n\r\n", limits)
    }
    outcomes(("A" * 25) + "\r\n\r\n", limits)
    outcomes("GET /next HTTP/1.1\r\nHost: h\r\n\r\n" * 3, limits)
  }

  test("handlesEveryFragmentBoundary") {
    val head = request("Content-Length: 3\r\nX-Test: abc\r\n", "POST")
    val bytes = {
      (head + "xyz" + "GET /next HTTP/1.0\r\n\r\n").getBytes(ISO_8859_1)
    }
    (1 until head.length).foreach { boundary =>
      val source = new ByteArrayInputStream(bytes) {
        override def read(b: Array[Byte], off: Int, len: Int): Int = {
          val maximum = if (pos < boundary) boundary - pos else 1
          super.read(b, off, math.min(len, maximum))
        }
      }
      val input = new BufferedInputStream(source, 16)
      try {
        assertEquals(read(input).get.framing, FixedLength(3))
        assertEquals(input.read(), 'x'.toInt)
        assertEquals(input.read(), 'y'.toInt)
        assertEquals(input.read(), 'z'.toInt)
        assertEquals(read(input).get.target, "/next")
        assertEquals(read(input), None)
      } finally input.close()
    }
  }

  test("reusedFieldBufferGivesEachHeadItsOwnFields") {
    val fields = new FieldBuffer(initialCapacity = 1)
    val many = (1 to 40).map(i => s"X-$i: $i\r\n").mkString
    val wire = "GET / HTTP/1.1\r\nHost: a\r\nX: 1\r\n\r\n" +
      "GET / HTTP/1.1\r\nHost: b\r\n" + many + "\r\n" +
      "GET / HTTP/1.0\r\n\r\n" +
      "GET / HTTP/1.1\r\nHost: c\r\n\r\n" +
      "GET / HTTP/1.1\r\nHost: d\r\nBad\r\n\r\n"
    val input = stream(wire)
    val first = read(input, HttpLimits.Default, fields).get.headers
    val second = read(input, HttpLimits.Default, fields).get.headers
    val third = read(input, HttpLimits.Default, fields).get.headers
    val fourth = read(input, HttpLimits.Default, fields).get.headers
    assertEquals(first, Vector("Host" -> "a", "X" -> "1"))
    assertEquals(second, ("Host" -> "b") +: (1 to 40).map(i => s"X-$i" -> i.toString).toVector)
    assertEquals(third, Vector.empty)
    assertEquals(fourth, Vector("Host" -> "c"))
    intercept[ParseException](read(input, HttpLimits.Default, fields))
    // A failed parse leaves fields behind; the next head must not see them.
    assertEquals(
      read(stream("GET / HTTP/1.1\r\nHost: e\r\n\r\n"), HttpLimits.Default, fields).get.headers,
      Vector("Host" -> "e")
    )
  }

  private def request(fields: String, method: String = "GET"): String = {
    method + " / HTTP/1.1\r\nHost: example.org\r\n" + fields + "\r\n"
  }

  private def stream(wire: String): ByteArrayInputStream = {
    new ByteArrayInputStream(wire.getBytes(ISO_8859_1))
  }

  // ConnectionInput reads lines straight from its buffer when the CRLF is buffered and falls back to the byte loop
  // otherwise. Small capacities force lines across buffer ends; a plain stream always takes the byte loop.
  private val capacities = List(1, 2, 3, 7, 16, 8192)

  private def outcome(input: InputStream, limits: HttpLimits): Either[(Int, String), Option[RequestHead]] = {
    try Right(read(input, limits))
    catch { case error: ParseException => Left((error.responseCode, error.getMessage)) }
  }

  /** The plain-stream outcome, after checking every ConnectionInput capacity agrees with it. */
  private def outcomes(wire: String, limits: HttpLimits): Either[(Int, String), Option[RequestHead]] = {
    val expected = outcome(stream(wire), limits)
    capacities.foreach { capacity =>
      val input = new ConnectionInput(new ReadTimeout(_ => ()), stream(wire), capacity)
      assertEquals(outcome(input, limits), expected, s"capacity $capacity for $wire")
    }
    expected
  }

  private def parse(wire: String, limits: HttpLimits = HttpLimits.Default): RequestHead = {
    outcomes(wire, limits) match {
      case Right(Some(head))     => head
      case Right(None)           => fail("Unexpected EOF: " + wire)
      case Left((code, message)) => fail(s"Unexpected rejection $code ($message): $wire")
    }
  }

  private def rejected(
      wire: String,
      code: Int,
      limits: HttpLimits = HttpLimits.Default
  ): Unit = {
    outcomes(wire, limits) match {
      case Left((actual, _)) => assertEquals(actual, code, "Response code for " + wire)
      case Right(_)          => fail("Expected rejection: " + wire)
    }
  }

}
