package ba.sake.potateh.internal

import java.io.{BufferedInputStream, ByteArrayInputStream, EOFException, IOException, InputStream}
import java.nio.charset.StandardCharsets.ISO_8859_1

class FixedLengthInputStreamTest extends munit.FunSuite {
  test("readsExactlyTheDeclaredBody") {
    val source = stream("\u00ffabcGET /next HTTP/1.0\r\n\r\n")
    val body = new FixedLengthInputStream(source, 4)
    assert(!(body.isComplete))
    assertEquals(body.read(), 255)
    val buffer = Array.fill[Byte](8)(42)
    assertEquals(body.read(buffer, 2, 6), 3)
    assertEquals(
      buffer.toSeq,
      Array[Byte](42, 42, 97, 98, 99, 42, 42, 42).toSeq
    )
    assert(body.isComplete)
    assertEquals(body.read(), -1)
    assertEquals(body.read(buffer), -1)
    assertEquals(body.read(buffer, 8, 0), 0)
    assertEquals(RequestHeadParser.read(source).get.target, "/next")
  }

  test("handlesFragmentedInput") {
    val payload = "abcdefghijklmnopqrstuvwxyz"
    val source = new ByteArrayInputStream(
      (payload + "GET / HTTP/1.0\r\n\r\n").getBytes(ISO_8859_1)
    ) {
      override def read(b: Array[Byte], off: Int, len: Int): Int = {
        super.read(b, off, math.min(len, 2))
      }
    }
    val input = new BufferedInputStream(source, 5)
    try {
      val body = new FixedLengthInputStream(input, payload.length)
      val buffer = new Array[Byte](7)
      val actual = new java.lang.StringBuilder()
      var count = body.read(buffer)
      while (count != -1) {
        assert(count > 0)
        actual.append(new String(buffer, 0, count, ISO_8859_1))
        count = body.read(buffer)
      }
      assertEquals(actual.toString(), payload)
      assert(body.isComplete)
      assertEquals(RequestHeadParser.read(input).get.target, "/")
    } finally input.close()
  }

  test("emptyBodiesAndZeroLengthReadsDoNotConsumeSource") {
    val source = new InputStream {
      override def read(): Int = {
        throw new AssertionError("Source must not be read")
      }
      override def available(): Int = {
        throw new AssertionError("Source must not be probed")
      }
    }
    val empty = new FixedLengthInputStream(source, 0)
    assert(empty.isComplete)
    assertEquals(empty.read(), -1)
    assertEquals(empty.read(new Array[Byte](1)), -1)
    assertEquals(empty.read(new Array[Byte](0)), 0)
    assertEquals(empty.available(), 0)
    assertEquals(empty.skip(Long.MaxValue), 0L)
    val nonempty = new FixedLengthInputStream(source, 1)
    assertEquals(nonempty.read(new Array[Byte](0)), 0)
    assertEquals(nonempty.skip(0), 0L)
    assertEquals(nonempty.skip(-1), 0L)
    assert(!(nonempty.isComplete))
  }

  test("rejectsInvalidArgumentsWithoutConsumingInput") {
    intercept[NullPointerException] { new FixedLengthInputStream(null, 1) }
    val source = stream("abcNEXT")
    intercept[IllegalArgumentException] {
      new FixedLengthInputStream(source, -1)
    }
    val body = new FixedLengthInputStream(source, 3)
    val buffer = new Array[Byte](4)
    intercept[NullPointerException] { body.read(null) }
    intercept[NullPointerException] { body.read(null, 0, 0) }
    List((-1, 1), (0, -1), (5, 0), (3, 2), (1, Int.MaxValue), (Int.MaxValue, 1))
      .foreach { case (offset, length) =>
        intercept[IndexOutOfBoundsException] {
          body.read(buffer, offset, length)
        }
      }
    assertEquals(body.skip(3), 3L)
    assert(body.isComplete)
    assertEquals(source.read(), 'N'.toInt)
    intercept[IndexOutOfBoundsException] { body.read(buffer, 0, -1) }
  }

  test("supportsLongBodyLengths") {
    val body = new FixedLengthInputStream(stream("abc"), Long.MaxValue)
    assertEquals(body.read(), 'a'.toInt)
    val buffer = new Array[Byte](8)
    assertEquals(body.read(buffer), 2)
    assertEquals(buffer(0), 'b'.toByte)
    assertEquals(buffer(1), 'c'.toByte)
    assert(!(body.isComplete))
    intercept[EOFException] { body.read() }
  }

  test("skipIsBoundedAndHandlesShortReads") {
    val source = {
      new ByteArrayInputStream(("a" * 5000 + "zNEXT").getBytes(ISO_8859_1)) {
        override def read(b: Array[Byte], off: Int, len: Int): Int = {
          super.read(b, off, math.min(len, 3))
        }
        override def skip(count: Long): Long = {
          throw new AssertionError("Must verify skipped body bytes")
        }
      }
    }
    val body = new FixedLengthInputStream(source, 5001)
    assertEquals(body.skip(Long.MinValue), 0L)
    assertEquals(body.skip(5000), 5000L)
    assert(!(body.isComplete))
    assertEquals(body.read(), 'z'.toInt)
    assertEquals(body.skip(1), 0L)
    assert(body.isComplete)
    assertEquals(source.read(), 'N'.toInt)
    val shortSource = stream("abcNEXT")
    val shortBody = new FixedLengthInputStream(shortSource, 3)
    assertEquals(shortBody.skip(Long.MaxValue), 3L)
    assertEquals(shortSource.read(), 'N'.toInt)
  }

  test("availabilityIsBoundedByRemainingBody") {
    val body = new FixedLengthInputStream(stream("abcNEXT"), 3)
    assertEquals(body.available(), 3)
    assertEquals(body.read(), 'a'.toInt)
    assertEquals(body.available(), 2)
    assertEquals(body.skip(2), 2L)
    assertEquals(body.available(), 0)
    val source = new InputStream {
      override def read(): Int = 'x'.toInt
      override def available(): Int = 0
    }
    val unknown = new FixedLengthInputStream(source, 1)
    assertEquals(unknown.available(), 0)
    assert(!(unknown.isComplete))
    assertEquals(unknown.read(), 'x'.toInt)
    assert(unknown.isComplete)
  }

  test("truncationIsTerminal") {
    List("single", "bulk", "skip").foreach { operation =>
      val body = new FixedLengthInputStream(stream("ab"), 3)
      assertEquals(body.read(), 'a'.toInt)
      assertEquals(body.read(), 'b'.toInt)
      val error = intercept[EOFException] {
        {
          operation match {
            case "single" => body.read()
            case "bulk"   => body.read(new Array[Byte](4))
            case "skip"   => body.skip(1)
          }
          ()
        }
      }
      assert(!(body.isComplete))
      assert(intercept[IOException] { body.read() } eq error)
      assert(intercept[IOException] { body.available() } eq error)
      body.close()
      assert(!(body.isComplete))
    }
  }

  test("sourceFailuresAreTerminal") {
    List("single", "bulk", "skip", "available").foreach { operation =>
      val error = new IOException("source failure")
      var broken = false
      var calls = 0
      val source = new ByteArrayInputStream("abcNEXT".getBytes(ISO_8859_1)) {
        override def read(): Int = {
          calls += 1
          if (broken) throw error
          super.read()
        }
        override def read(b: Array[Byte], off: Int, len: Int): Int = {
          calls += 1
          if (broken) throw error
          super.read(b, off, len)
        }
        override def available(): Int = {
          calls += 1
          if (broken) throw error
          super.available()
        }
      }
      val body = new FixedLengthInputStream(source, 3)
      assertEquals(body.read(), 'a'.toInt)
      broken = true
      assert(intercept[IOException] {
        {
          operation match {
            case "single"    => body.read()
            case "bulk"      => body.read(new Array[Byte](4))
            case "skip"      => body.skip(1)
            case "available" => body.available()
          }
          ()
        }
      } eq error)
      val callsAtFailure = calls
      broken = false
      assert(intercept[IOException] { body.read() } eq error)
      assert(intercept[IOException] { body.read(new Array[Byte](4)) } eq error)
      assert(intercept[IOException] { body.skip(1) } eq error)
      assert(intercept[IOException] { body.available() } eq error)
      assertEquals(calls, callsAtFailure)
      assert(!(body.isComplete))
      assertEquals(source.read(), 'b'.toInt)
    }
  }

  test("closePreservesConnectionOwnership") {
    var sourceClosed = false
    val source = new ByteArrayInputStream("abcNEXT".getBytes(ISO_8859_1)) {
      override def close(): Unit = sourceClosed = true
    }
    val body = new FixedLengthInputStream(source, 3)
    assertEquals(body.read(), 'a'.toInt)
    body.close()
    body.close()
    assert(!(body.isComplete))
    assert(!(sourceClosed))
    intercept[IOException] { body.read() }
    intercept[IOException] { body.read(new Array[Byte](4)) }
    intercept[IOException] { body.read(new Array[Byte](0)) }
    intercept[IOException] { body.skip(0) }
    intercept[IOException] { body.available() }
    assertEquals(
      source.read(),
      'b'.toInt
    ) // Closing did not drain unread bytes.
    val complete = new FixedLengthInputStream(source, 1)
    assertEquals(complete.read(), 'c'.toInt)
    complete.close()
    assert(complete.isComplete)
    assert(!(sourceClosed))
    assertEquals(source.read(), 'N'.toInt)
  }

  test("doesNotSupportMarkOrReset") {
    val body = new FixedLengthInputStream(stream("abcNEXT"), 3)
    assert(!(body.markSupported()))
    assertEquals(body.read(), 'a'.toInt)
    body.mark(10)
    assertEquals(body.read(), 'b'.toInt)
    intercept[IOException] { body.reset() }
    assertEquals(body.read(), 'c'.toInt)
    assert(body.isComplete)
  }

  test("readAllBytesReturnsExactlyTheDeclaredBodyAndLeavesTheNextRequest") {
    val source = stream("abcdeGET /next HTTP/1.0\r\n\r\n")
    val body = new FixedLengthInputStream(source, 5)
    assertEquals(new String(body.readAllBytes(), ISO_8859_1), "abcde")
    assert(body.isComplete)
    assertEquals(body.readAllBytes().length, 0)
    assertEquals(RequestHeadParser.read(source).get.target, "/next")
  }

  test("transferToWritesExactlyTheBodyThroughConnectionInputAndLeavesTheNextRequest") {
    val payload = Array.tabulate[Byte](100_000)(index => (index % 251).toByte)
    val next = "GET /next HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(ISO_8859_1)
    val fragmented = new ByteArrayInputStream(payload ++ next) {
      override def read(b: Array[Byte], off: Int, len: Int): Int = super.read(b, off, math.min(len, 777))
    }
    for (capacity <- List(1, 7, 8192)) {
      fragmented.reset()
      val source = new ConnectionInput(new ReadTimeout(_ => ()), fragmented, capacity)
      // A byte read first leaves the rest of the buffer for transferTo to write directly.
      val body = new FixedLengthInputStream(source, payload.length)
      assertEquals(body.read(), payload(0) & 0xff)
      val out = new java.io.ByteArrayOutputStream
      assertEquals(body.transferTo(out), payload.length - 1L)
      assert(java.util.Arrays.equals(out.toByteArray, payload.drop(1)), s"capacity $capacity")
      assert(body.isComplete)
      assertEquals(body.transferTo(out), 0L)
      assertEquals(RequestHeadParser.read(source).get.target, "/next")
    }
  }

  test("transferToWorksOnAnyInputStream") {
    val source = stream("abcdeGET /next HTTP/1.0\r\n\r\n")
    val body = new FixedLengthInputStream(source, 5)
    val out = new java.io.ByteArrayOutputStream
    assertEquals(body.transferTo(out), 5L)
    assertEquals(new String(out.toByteArray, ISO_8859_1), "abcde")
    assertEquals(RequestHeadParser.read(source).get.target, "/next")
  }

  test("transferToOnATruncatedBodyFailsAndStaysFailed") {
    for (connection <- List(false, true)) {
      val raw = new ByteArrayInputStream("abc".getBytes(ISO_8859_1))
      val source = if (connection) new ConnectionInput(new ReadTimeout(_ => ()), raw) else raw
      val body = new FixedLengthInputStream(source, 10)
      val out = new java.io.ByteArrayOutputStream
      intercept[EOFException](body.transferTo(out))
      assertEquals(new String(out.toByteArray, ISO_8859_1), "abc")
      assert(!body.isComplete)
      intercept[EOFException](body.read())
    }
  }

  test("transferToOutputFailuresPropagateWithoutFailingTheBody") {
    for (connection <- List(false, true)) {
      val raw = new ByteArrayInputStream("abcdef".getBytes(ISO_8859_1))
      val source = if (connection) new ConnectionInput(new ReadTimeout(_ => ()), raw) else raw
      val body = new FixedLengthInputStream(source, 6)
      val broken = new java.io.OutputStream {
        override def write(value: Int): Unit = throw new IOException("client gone")
        override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = throw new IOException("client gone")
      }
      assertEquals(intercept[IOException](body.transferTo(broken)).getMessage, "client gone")
      // Only the write failed, so the body is not failed. From ConnectionInput the unwritten bytes stay unconsumed;
      // from another stream they were already read into the scratch buffer.
      val next = body.read()
      if (connection) assertEquals(next, 'a'.toInt) else assertEquals(next, -1)
    }
  }

  test("readNBytesStopsAtTheRequestedCountOrTheBodyEnd") {
    val source = stream("abcdeGET /next HTTP/1.0\r\n\r\n")
    val body = new FixedLengthInputStream(source, 5)
    assertEquals(body.readNBytes(0).length, 0)
    assertEquals(new String(body.readNBytes(2), ISO_8859_1), "ab")
    assertEquals(new String(body.readNBytes(100), ISO_8859_1), "cde")
    assert(body.isComplete)
    intercept[IllegalArgumentException](body.readNBytes(-1))
    assertEquals(RequestHeadParser.read(source).get.target, "/next")
  }

  test("readAllBytesGrowsPastTheInitialCapacityFromFragmentedInput") {
    val payload = Array.tabulate[Byte](200_000)(index => (index % 251).toByte)
    val source = new ByteArrayInputStream(payload) {
      override def read(b: Array[Byte], off: Int, len: Int): Int = super.read(b, off, math.min(len, 777))
    }
    val actual = new FixedLengthInputStream(source, payload.length).readAllBytes()
    assertEquals(actual.length, payload.length)
    assert(java.util.Arrays.equals(actual, payload))
  }

  test("readAllBytesOnATruncatedBodyFailsAndStaysFailed") {
    val body = new FixedLengthInputStream(stream("abc"), 10)
    intercept[EOFException](body.readAllBytes())
    assert(!body.isComplete)
    intercept[EOFException](body.readNBytes(1))
  }

  test("readAllBytesDoesNotAllocateTheDeclaredLengthUpFront") {
    // A huge declared length with a short stream must fail on EOF, not on allocation.
    val body = new FixedLengthInputStream(stream("abc"), Int.MaxValue - 8)
    intercept[EOFException](body.readAllBytes())
    // Like InputStream.readAllBytes, a body longer than any array fails before reading. munit's intercept
    // rethrows fatal errors, so match it directly.
    val tooLong = new FixedLengthInputStream(stream(""), Int.MaxValue.toLong)
    val error = try {
      tooLong.readAllBytes()
      None
    } catch { case expected: OutOfMemoryError => Some(expected) }
    assertEquals(error.map(_.getMessage), Some("Required array size too large"))
  }

  private def stream(value: String): ByteArrayInputStream = {
    new ByteArrayInputStream(value.getBytes(ISO_8859_1))
  }

}
