package ba.sake.potateh

import java.io.{ByteArrayInputStream, OutputStream}
import java.net.{InetSocketAddress, Socket, SocketException}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{CountDownLatch, TimeUnit}

import scala.concurrent.duration.*

import javax.net.ssl.{KeyManagerFactory, SSLContext, TrustManagerFactory}

class TlsTest extends munit.FunSuite {
  private lazy val context: SSLContext = {
    val encoded = """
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
"""
    val bytes = Base64.getMimeDecoder().decode(encoded)
    val password = "changeit".toCharArray
    val keys = KeyStore.getInstance("PKCS12")
    keys.load(new ByteArrayInputStream(bytes), password)
    val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    keyManagers.init(keys, password)
    val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    trustManagers.init(keys)
    val context = SSLContext.getInstance("TLS")
    context.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null)
    context
  }

  private val config = ServerConfig.Default
    .withBindAddress(new InetSocketAddress("127.0.0.1", 0))
    .withServerSocketFactory(() => context.getServerSocketFactory().createServerSocket())

  test("configured TLS listener serves HTTPS") {
    val server = Server.start(config)(_ => Response(body = ResponseBody.bytes("secure".getBytes(UTF_8))))
    try {
      val socket = context.getSocketFactory().createSocket("127.0.0.1", server.address.getPort())
      try {
        socket.setSoTimeout(5000)
        socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(UTF_8))
        val response = new String(socket.getInputStream().readAllBytes(), UTF_8)
        assert(response.startsWith("HTTP/1.1 200"))
        assert(response.endsWith("secure"))
      } finally socket.close()
    } finally server.stop()
  }

  test("stop ends an upgraded TLS connection whose handler waits for input") {
    val returned = new CountDownLatch(1)
    val server = Server.start(config) { _ =>
      Response.upgrade("echo") { connection =>
        connection.output.write(connection.input.read())
        connection.output.flush()
        try connection.input.read()
        finally returned.countDown()
      }
    }
    try {
      val socket = context.getSocketFactory().createSocket("127.0.0.1", server.address.getPort())
      try {
        socket.setSoTimeout(5000)
        socket
          .getOutputStream()
          .write(
            "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: upgrade\r\nUpgrade: echo\r\n\r\nx".getBytes(UTF_8)
          )
        val input = socket.getInputStream()
        val head = new StringBuilder
        while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar)
        assert(head.startsWith("HTTP/1.1 101"))
        assertEquals(input.read(), 'x'.toInt)
        val start = System.nanoTime()
        server.stop()
        assert(returned.await(0, TimeUnit.SECONDS))
        assert(System.nanoTime() - start < 3_000_000_000L)
      } finally socket.close()
    } finally server.stop()
  }

  test("abort does not wait for a TLS write that is stuck on a client that does not read") {
    val aborted = new CountDownLatch(1)
    val returned = new CountDownLatch(1)
    val server = Server.start(config.withOnError(_ => ())) { _ =>
      Response.upgrade("echo") { connection =>
        val written = new AtomicInteger
        val watcher = new Thread(() => {
          var previous = -1
          while (written.get() != previous) {
            previous = written.get()
            Thread.sleep(300)
          }
          connection.abort()
          aborted.countDown()
        })
        watcher.start()
        try {
          while (true) {
            connection.output.write(new Array[Byte](100000))
            written.incrementAndGet()
          }
        } finally returned.countDown()
      }
    }
    try {
      val socket = context.getSocketFactory().createSocket("127.0.0.1", server.address.getPort())
      try {
        socket
          .getOutputStream()
          .write("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: upgrade\r\nUpgrade: echo\r\n\r\n".getBytes(UTF_8))
        assert(aborted.await(5, TimeUnit.SECONDS), "abort is blocked")
        assert(returned.await(5, TimeUnit.SECONDS), "the write is blocked")
      } finally socket.close()
    } finally server.stop()
  }

  private val request = "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n"
  private val upgradeRequest = {
    "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: upgrade\r\nUpgrade: echo\r\n\r\n"
  }

  /** Writes until the client, which does not read, blocks it. */
  private def flood(out: OutputStream, writes: AtomicInteger): Unit = {
    while (true) {
      out.write(new Array[Byte](100000))
      writes.incrementAndGet()
    }
  }

  private def awaitStall(progress: AtomicInteger): Unit = {
    var previous = 0
    while (progress.get() == 0 || progress.get() != previous) {
      previous = progress.get()
      Thread.sleep(300)
    }
  }

  private def withClients(server: Server, count: Int)(use: Vector[Socket] => Unit): Unit = {
    val clients = Vector.fill(count)(context.getSocketFactory().createSocket("127.0.0.1", server.address.getPort()))
    try use(clients)
    finally {
      // Resetting them also frees a server that is stuck, so a failing test ends.
      clients.foreach { client =>
        try client.setSoLinger(true, 0)
        catch { case _: SocketException => () } // macOS refuses this once the server has reset the connection.
        client.close()
      }
    }
  }

  private def assertStops(server: Server): Unit = {
    val stopped = new CountDownLatch(1)
    val stopper = new Thread(() => {
      server.stop()
      stopped.countDown()
    })
    stopper.setDaemon(true)
    stopper.start()
    assert(stopped.await(5, TimeUnit.SECONDS), "stop is blocked")
  }

  private val stuckConfig = config
    .withOnError(_ => ())
    .withTimeouts(config.timeouts.withShutdownGrace(500.millis))

  test("write timeouts end every TLS write that is stuck on a client that does not read") {
    val writes = new AtomicInteger
    val returned = new CountDownLatch(3)
    val server = Server.start(stuckConfig.withTimeouts(stuckConfig.timeouts.withWriteTimeout(500.millis))) { _ =>
      Response(body = ResponseBody.Writer() { out =>
        try flood(out, writes)
        finally returned.countDown()
      })
    }
    try {
      withClients(server, 3) { clients =>
        clients.foreach(_.getOutputStream().write(request.getBytes(UTF_8)))
        assert(returned.await(5, TimeUnit.SECONDS), "a write is blocked")
      }
    } finally server.stop()
  }

  test("stop does not wait for a TLS response that is stuck on a client that does not read") {
    val writes = new AtomicInteger
    val server = Server.start(stuckConfig)(_ => Response(body = ResponseBody.Writer()(flood(_, writes))))
    try {
      withClients(server, 2) { clients =>
        clients.foreach(_.getOutputStream().write(request.getBytes(UTF_8)))
        awaitStall(writes)
        assertStops(server)
      }
    } finally server.stop()
  }

  test("stop does not wait for an upgraded TLS write that is stuck on a client that does not read") {
    val writes = new AtomicInteger
    val server = Server.start(stuckConfig) { _ =>
      Response.upgrade("echo")(connection => flood(connection.output, writes))
    }
    try {
      withClients(server, 2) { clients =>
        clients.foreach(_.getOutputStream().write(upgradeRequest.getBytes(UTF_8)))
        awaitStall(writes)
        assertStops(server)
      }
    } finally server.stop()
  }

  test("stop does not wait for the delayed flush of an idle TLS connection") {
    val served = new AtomicInteger
    val server = Server.start(stuckConfig) { _ =>
      served.incrementAndGet()
      Response(body = ResponseBody.bytes(new Array[Byte](7000)))
    }
    try {
      withClients(server, 1) { clients =>
        // One request at a time, so each response is flushed while the connection waits for the next one.
        var stalled = false
        while (!stalled) {
          val before = served.get()
          clients.head.getOutputStream().write(request.getBytes(UTF_8))
          val deadline = System.nanoTime() + 1_000_000_000L
          while (served.get() == before && System.nanoTime() < deadline) Thread.sleep(1)
          stalled = served.get() == before
        }
        assertStops(server)
      }
    } finally server.stop()
  }

  test("stop closes an idle TLS connection cleanly") {
    val server = Server.start(config)(_ => Response(body = ResponseBody.bytes("secure".getBytes(UTF_8))))
    try {
      withClients(server, 1) { clients =>
        clients.head.setSoTimeout(5000)
        clients.head.getOutputStream().write(request.getBytes(UTF_8))
        val input = clients.head.getInputStream()
        val head = new StringBuilder
        while (!head.endsWith("secure")) head.append(input.read().toChar)
        assertStops(server)
        // A reset, or an end without the TLS goodbye, would throw.
        assertEquals(input.read(), -1)
      }
    } finally server.stop()
  }
}
