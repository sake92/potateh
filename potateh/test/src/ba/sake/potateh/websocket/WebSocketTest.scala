package ba.sake.potateh.websocket

import java.io.{ByteArrayOutputStream, DataInputStream}
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import java.util.concurrent.{CountDownLatch, TimeUnit}

import scala.concurrent.duration.*

import ba.sake.potateh.*

/** Exercises the protocol with hand-made frames over real sockets. */
class WebSocketTest extends munit.FunSuite {
  override val munitTimeout = 60.seconds

  private val config = ServerConfig.Default
    .withOnError(_ => ())
    .withBindAddress(new InetSocketAddress("127.0.0.1", 0))
    .withTimeouts(HttpTimeouts.Default.withIdleTimeout(300.millis).withShutdownGrace(5.seconds))

  private val settings = WebSocketConfig.Default.withMaxMessageBytes(100000).withCloseTimeout(1.second)

  private val Key = "dGhlIHNhbXBsZSBub25jZQ=="

  private case class Frame(first: Int, payload: Array[Byte]) {
    def opcode: Int = first & 0x0f

    def text: String = new String(payload, UTF_8)

    def closeCode: Int = (payload(0) & 0xff) << 8 | (payload(1) & 0xff)
  }

  private final class Client(val socket: Socket) {
    private val input = new DataInputStream(socket.getInputStream)

    def sendRaw(bytes: Array[Byte]): Unit = {
      socket.getOutputStream.write(bytes)
      socket.getOutputStream.flush()
    }

    def send(frames: Array[Byte]*): Unit = sendRaw(frames.flatten.toArray)

    def readHead(): Vector[String] = {
      val head = new StringBuilder
      while (!head.endsWith("\r\n\r\n")) head.append(input.readByte().toChar)
      head.toString.split("\r\n").toVector
    }

    def readFrame(): Frame = {
      val first = input.readByte() & 0xff
      val short = input.readByte() & 0xff
      assertEquals(short & 0x80, 0, "server frames are not masked")
      val length = short match {
        case 126 => input.readUnsignedShort()
        case 127 => input.readLong().toInt
        case _   => short
      }
      val payload = new Array[Byte](length)
      input.readFully(payload)
      Frame(first, payload)
    }

    def assertClosed(): Unit = {
      val actual = try input.read()
      catch { case _: java.net.SocketException => -1 }
      assertEquals(actual, -1)
    }

    /** Expects the server to fail the connection with `code`. */
    def assertFailed(code: Int): Unit = {
      val frame = readFrame()
      assertEquals(frame.first, 0x88)
      assertEquals(frame.closeCode, code)
      assertClosed()
    }
  }

  private def frame(
      opcode: Int,
      payload: Array[Byte] = Array.emptyByteArray,
      last: Boolean = true,
      masked: Boolean = true,
      reserved: Int = 0
  ): Array[Byte] = {
    val out = new ByteArrayOutputStream
    out.write((if (last) 0x80 else 0) | reserved | opcode)
    val maskBit = if (masked) 0x80 else 0
    val length = payload.length
    if (length <= 125) out.write(maskBit | length)
    else if (length <= 0xffff) {
      out.write(maskBit | 126)
      out.write(length >>> 8)
      out.write(length)
    } else {
      out.write(maskBit | 127)
      (7 to 0 by -1).foreach(index => out.write((length.toLong >>> (8 * index)).toInt))
    }
    if (masked) {
      val mask = Array[Byte](0x12, 0x34, 0xab.toByte, 0xff.toByte)
      out.write(mask)
      out.write(payload.zipWithIndex.map { case (byte, index) => (byte ^ mask(index % 4)).toByte })
    } else out.write(payload)
    out.toByteArray
  }

  private def text(value: String): Array[Byte] = frame(1, value.getBytes(UTF_8))

  private def close(code: Int, reason: String = ""): Array[Byte] = {
    frame(8, Array((code >>> 8).toByte, code.toByte) ++ reason.getBytes(UTF_8))
  }

  private def handshake(fields: String = ""): String = {
    "GET /ws HTTP/1.1\r\nHost: localhost\r\nConnection: keep-alive, Upgrade\r\nUpgrade: WebSocket\r\n" +
      s"Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: $Key\r\n$fields\r\n"
  }

  private def withServer[A](
      webSocket: WebSocketConfig = settings,
      server: ServerConfig = config
  )(handle: WebSocket => Unit)(test: Server => A): A = {
    val running = Server.start(server)(request => WebSocket.upgrade(request, webSocket)(handle))
    try test(running)
    finally running.stop()
  }

  private def withSocket[A](server: Server)(test: Client => A): A = {
    val socket = new Socket()
    try {
      socket.connect(server.address, 1000)
      socket.setSoTimeout(5000)
      socket.setTcpNoDelay(true)
      test(new Client(socket))
    } finally socket.close()
  }

  private def connected[A](server: Server)(test: Client => A): A = withSocket(server) { client =>
    client.sendRaw(handshake().getBytes(ISO_8859_1))
    assertEquals(client.readHead().head, "HTTP/1.1 101 Switching Protocols")
    test(client)
  }

  private def echo(webSocket: WebSocket): Unit = webSocket.foreach(webSocket.send)

  /** Returns once `progress` has not moved for a while: the sender is blocked. */
  private def awaitStuck(progress: AtomicInteger): Unit = {
    var previous = -1
    while (progress.get() != previous) {
      previous = progress.get()
      Thread.sleep(300)
    }
  }

  private def await(latch: CountDownLatch): Unit = assert(latch.await(5, TimeUnit.SECONDS))

  test("accepts a handshake and selects the client's preferred supported subprotocol") {
    val selected = new AtomicReference[Option[String]](None)
    withServer(settings.withSubprotocols(Vector("b", "c"))) { webSocket =>
      selected.set(webSocket.subprotocol)
    } { server =>
      withSocket(server) { client =>
        client.sendRaw(handshake("Sec-WebSocket-Protocol: a, c\r\nSec-WebSocket-Protocol: b\r\n").getBytes(ISO_8859_1))
        val head = client.readHead()
        assertEquals(head.head, "HTTP/1.1 101 Switching Protocols")
        assert(head.contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo="))
        assert(head.contains("Sec-WebSocket-Protocol: c"))
        assertEquals(client.readFrame().closeCode, 1000)
      }
      assertEquals(selected.get(), Some("c"))
      withSocket(server) { client =>
        client.sendRaw(handshake("Sec-WebSocket-Protocol: a\r\n").getBytes(ISO_8859_1))
        assert(!client.readHead().exists(_.startsWith("Sec-WebSocket-Protocol")))
      }
    }
  }

  test("refuses requests that are not a valid handshake and keeps serving HTTP") {
    withServer()(echo) { server =>
      withSocket(server) { client =>
        def refused(request: String, status: Int): Unit = {
          client.sendRaw(request.getBytes(ISO_8859_1))
          val head = client.readHead()
          assertEquals(head.head.split(' ')(1).toInt, status, request)
          if (status == 426) {
            assert(head.contains("Upgrade: websocket"))
            assert(head.contains("Sec-WebSocket-Version: 13"))
          }
        }
        refused("GET /ws HTTP/1.1\r\nHost: localhost\r\n\r\n", 426)
        refused(handshake().replace("Version: 13", "Version: 8"), 426)
        refused(handshake().replace("keep-alive, Upgrade", "keep-alive"), 426)
        refused(handshake().replace("GET", "DELETE"), 400)
        refused(handshake().replace(Key, "short"), 400)
        refused(handshake().replace(Key, "!" * 24), 400)
        refused(handshake(s"Sec-WebSocket-Key: $Key\r\n"), 400)
      }
    }
  }

  test("echoes text and binary of every length encoding, unmasked and with their own opcode") {
    withServer()(echo) { server =>
      connected(server) { client =>
        for (size <- List(0, 1, 5, 125, 126, 8191, 8192, 65535, 65536, 100000)) {
          val payload = Array.tabulate[Byte](size)(index => (index * 31).toByte)
          client.send(frame(2, payload))
          val binary = client.readFrame()
          assertEquals(binary.first, 0x82)
          assert(binary.payload.sameElements(payload), s"size $size")
          val ascii = "x" * size
          client.send(text(ascii))
          val received = client.readFrame()
          assertEquals(received.first, 0x81)
          assertEquals(received.text, ascii)
        }
        client.send(text("čćž 🥔"))
        assertEquals(client.readFrame().text, "čćž 🥔")
      }
    }
  }

  test("answers frames sent with the handshake, in bursts and one byte at a time, in order") {
    withServer()(echo) { server =>
      withSocket(server) { client =>
        client.sendRaw(handshake().getBytes(ISO_8859_1) ++ text("early"))
        client.readHead()
        assertEquals(client.readFrame().text, "early")
        val burst = (0 until 5000).map(index => s"message $index")
        val writer = new Thread(() => client.send(burst.map(text)*))
        writer.start()
        burst.foreach(expected => assertEquals(client.readFrame().text, expected))
        writer.join()
        (text("drip") ++ text("drop")).foreach(byte => client.sendRaw(Array(byte)))
        assertEquals(client.readFrame().text, "drip")
        assertEquals(client.readFrame().text, "drop")
      }
    }
  }

  test("joins fragments and answers pings between them") {
    withServer()(echo) { server =>
      connected(server) { client =>
        val bytes = "č🥔".getBytes(UTF_8)
        // Split inside a character.
        client.send(
          frame(1, bytes.take(1), last = false),
          frame(9, "ping".getBytes(UTF_8)),
          frame(0, bytes.slice(1, 3), last = false),
          frame(0, last = false),
          frame(10),
          frame(0, bytes.drop(3))
        )
        val pong = client.readFrame()
        assertEquals(pong.first, 0x8a)
        assertEquals(pong.text, "ping")
        val message = client.readFrame()
        assertEquals(message.first, 0x81)
        assertEquals(message.text, "č🥔")
        val many = Array.tabulate[Byte](100000)(_.toByte)
        client.send(
          (frame(2, last = false) +: many.map(byte => frame(0, Array(byte), last = false)).toVector :+ frame(0))*
        )
        assert(client.readFrame().payload.sameElements(many))
      }
    }
  }

  test("fails the connection on protocol violations") {
    val closeOne = frame(8, Array[Byte](3))
    val cases = List(
      "unmasked" -> (frame(1, masked = false), 1002),
      "reserved bit" -> (frame(1, reserved = 0x40), 1002),
      "unknown data opcode" -> (frame(3), 1002),
      "unknown control opcode" -> (frame(11), 1002),
      "fragmented control" -> (frame(9, last = false), 1002),
      "long control" -> (frame(9, new Array[Byte](126)), 1002),
      "continuation without a message" -> (frame(0), 1002),
      "new message inside a message" -> (frame(1, last = false) ++ frame(1), 1002),
      "negative length" -> (Array[Byte](0x82.toByte, 0xff.toByte) ++ Array.fill[Byte](12)(-1), 1002),
      "invalid UTF-8" -> (frame(1, Array[Byte](0xc3.toByte, 0x28)), 1007),
      "surrogate in UTF-8" -> (frame(1, Array[Byte](0xed.toByte, 0xa0.toByte, 0x80.toByte)), 1007),
      "truncated UTF-8" -> (frame(1, "č".getBytes(UTF_8).take(1)), 1007),
      "too big" -> (frame(2, new Array[Byte](100001)), 1009),
      "too big when joined" -> (frame(2, new Array[Byte](100000), last = false) ++ frame(0, new Array[Byte](1)), 1009),
      "one-byte close" -> (closeOne, 1002),
      "reserved close code" -> (close(1005), 1002),
      "unassigned close code" -> (close(2999), 1002),
      "close reason not UTF-8" -> (frame(8, Array[Byte](3, 0xe8.toByte, 0xff.toByte)), 1007)
    )
    withServer()(echo) { server =>
      for ((name, (wire, code)) <- cases) {
        connected(server) { client =>
          client.send(text("before"), wire)
          assertEquals(client.readFrame().text, "before", name)
          clue(name)
          client.assertFailed(code)
        }
      }
    }
  }

  test("confirms a client close and exposes its status") {
    val status = new AtomicReference[Option[WebSocket.CloseStatus]](None)
    def closing(wire: Array[Byte])(check: Client => Unit): Option[WebSocket.CloseStatus] = {
      val finished = new CountDownLatch(1)
      withServer() { webSocket =>
        echo(webSocket)
        assertEquals(webSocket.receive().isEmpty, true)
        intercept[WebSocketClosedException](webSocket.send("late"))
        webSocket.close()
        status.set(webSocket.closeStatus)
        finished.countDown()
      } { server =>
        connected(server) { client =>
          client.send(wire)
          check(client)
          client.assertClosed()
        }
        await(finished)
        status.get()
      }
    }
    val normal = closing(close(1000, "bye")) { client =>
      val reply = client.readFrame()
      assertEquals(reply.first, 0x88)
      assertEquals(reply.closeCode, 1000)
    }
    assertEquals(normal, Some((code = 1000, reason = "bye")))
    val empty = closing(frame(8))(client => assertEquals(client.readFrame().payload.length, 0))
    assertEquals(empty, Some((code = 1005, reason = "")))
  }

  test("a lost connection ends receive with status 1006 and is not reported") {
    val status = new AtomicReference[Option[WebSocket.CloseStatus]](None)
    val finished = new CountDownLatch(1)
    val errors = new AtomicReference[Throwable](null)
    withServer(server = config.withOnError(errors.set)) { webSocket =>
      echo(webSocket)
      status.set(webSocket.closeStatus)
      finished.countDown()
    } { server =>
      connected(server)(_.send(frame(1, Array[Byte](1), last = false)))
      await(finished)
      assertEquals(status.get(), Some((code = 1006, reason = "")))
      assertEquals(errors.get(), null)
    }
  }

  test("a server close carries its code, ignores later messages and waits for the client") {
    withServer() { webSocket =>
      webSocket.send("last")
      webSocket.close(4000, "done")
    } { server =>
      connected(server) { client =>
        assertEquals(client.readFrame().text, "last")
        val closing = client.readFrame()
        assertEquals(closing.closeCode, 4000)
        assertEquals(new String(closing.payload.drop(2), UTF_8), "done")
        client.send(text("ignored"), frame(9), close(4000))
        client.assertClosed()
      }
      // A client that never confirms is dropped after the close timeout.
      connected(server) { client =>
        client.readFrame()
        client.readFrame()
        val start = System.nanoTime()
        client.assertClosed()
        assert(System.nanoTime() - start < 3.seconds.toNanos)
      }
    }
  }

  test("validates close arguments") {
    val failures = new AtomicReference[Int](0)
    withServer() { webSocket =>
      for (code <- List(0, 999, 1004, 1005, 1006, 1015, 2999, 5000)) {
        intercept[IllegalArgumentException](webSocket.close(code))
        failures.updateAndGet(_ + 1)
      }
      intercept[IllegalArgumentException](webSocket.close(1000, "č" * 62))
      webSocket.close(1000, "x" * 123)
    } { server =>
      connected(server)(client => assertEquals(client.readFrame().payload.length, 125))
      assertEquals(failures.get(), 8)
    }
  }

  test("a handler failure closes with 1011 and is reported") {
    val reported = new AtomicReference[Throwable](null)
    val latch = new CountDownLatch(1)
    val server = config.withOnError { error =>
      reported.set(error)
      latch.countDown()
    }
    withServer(server = server)(_ => throw new IllegalStateException("boom")) { server =>
      connected(server) { client =>
        assertEquals(client.readFrame().closeCode, 1011)
        client.send(close(1011))
        client.assertClosed()
      }
      await(latch)
      assertEquals(reported.get().getMessage, "boom")
    }
  }

  test("replies leave before the handler finishes with the next buffered message") {
    val release = new CountDownLatch(1)
    withServer() { webSocket =>
      webSocket.foreach {
        case message: WebSocketMessage.Text if message.value == "wait" => await(release)
        case message                                                   => webSocket.send(message)
      }
    } { server =>
      connected(server) { client =>
        try {
          client.send(text("first"), text("wait"))
          assertEquals(client.readFrame().text, "first")
        } finally release.countDown()
      }
    }
  }

  test("several threads can send whole frames while the handler receives") {
    val perThread = 500
    withServer() { webSocket =>
      val senders = (0 until 4).map { id =>
        new Thread(() => (0 until perThread).foreach(index => webSocket.send(s"$id:$index:" + "x" * (index % 300))))
      }
      senders.foreach(_.start())
      echo(webSocket)
      senders.foreach(_.join())
    } { server =>
      connected(server) { client =>
        val next = Array.fill(4)(0)
        for (_ <- 0 until 4 * perThread) {
          val parts = client.readFrame().text.split(":", -1)
          val id = parts(0).toInt
          assertEquals(parts(1).toInt, next(id))
          assertEquals(parts(2).length, next(id) % 300)
          next(id) += 1
        }
      }
    }
  }

  test("another thread can abort a send that is stuck on a client that does not read") {
    val sent = new AtomicInteger
    val sendFailure = new AtomicReference[Throwable](null)
    val status = new AtomicReference[Option[WebSocket.CloseStatus]](None)
    val errors = new AtomicReference[Throwable](null)
    val finished = new CountDownLatch(1)
    withServer(server = config.withOnError(errors.set)) { webSocket =>
      val watcher = new Thread(() => {
        awaitStuck(sent)
        webSocket.abort()
      })
      watcher.start()
      val message = new Array[Byte](100000)
      try {
        while (true) {
          webSocket.send(message)
          sent.incrementAndGet()
        }
      } catch { case error: WebSocketClosedException => sendFailure.set(error) }
      assertEquals(webSocket.receive().isEmpty, true)
      status.set(webSocket.closeStatus)
      finished.countDown()
    } { server =>
      connected(server)(_ => await(finished))
      assert(sendFailure.get() != null)
      assertEquals(status.get(), Some((code = 1006, reason = "")))
      assertEquals(errors.get(), null)
    }
  }

  test("abort ends a blocked receive, and nothing can be sent afterwards") {
    val outcome = new AtomicReference[(received: Option[WebSocketMessage], status: Option[WebSocket.CloseStatus])](null)
    val finished = new CountDownLatch(1)
    withServer() { webSocket =>
      val aborter = new Thread(() => {
        Thread.sleep(200)
        webSocket.abort()
        webSocket.abort()
      })
      aborter.start()
      outcome.set((received = webSocket.receive(), status = webSocket.closeStatus))
      intercept[WebSocketClosedException](webSocket.send("late"))
      webSocket.close()
      finished.countDown()
    } { server =>
      connected(server) { client =>
        await(finished)
        client.assertClosed()
      }
      assertEquals(outcome.get().received, None)
      assertEquals(outcome.get().status, Some((code = 1006, reason = "")))
    }
  }

  test("receiving on another thread is rejected") {
    val failure = new AtomicReference[Throwable](null)
    withServer() { webSocket =>
      val thread = new Thread(() => {
        try {
          webSocket.receive()
          ()
        } catch { case error: IllegalStateException => failure.set(error) }
      })
      thread.start()
      thread.join()
    }(server => connected(server)(client => assertEquals(client.readFrame().closeCode, 1000)))
    assert(failure.get() != null)
  }

  test("pings a silent client, keeps it while it answers and drops it when it does not") {
    withServer(settings.withPingInterval(300.millis))(echo) { server =>
      connected(server) { client =>
        (0 until 3).foreach { _ =>
          val ping = client.readFrame()
          assertEquals(ping.first, 0x89)
          client.send(frame(10, ping.payload))
        }
        client.send(text("alive"))
        assertEquals(client.readFrame().text, "alive")
        assertEquals(client.readFrame().first, 0x89)
        client.assertClosed()
      }
    }
  }

  test("server stop says goodbye with 1001 without using up the grace") {
    withServer()(echo) { server =>
      connected(server) { client =>
        client.send(text("x"))
        assertEquals(client.readFrame().text, "x")
        val start = System.nanoTime()
        server.stop()
        assert(System.nanoTime() - start < 3.seconds.toNanos)
        assertEquals(client.readFrame().closeCode, 1001)
        client.assertClosed()
      }
    }
  }
}
