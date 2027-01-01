package ba.sake.potateh.websocket

import java.net.http.{HttpClient, WebSocket as JdkWebSocket}
import java.net.{InetSocketAddress, URI}
import java.util.concurrent.{CompletionStage, Executors, LinkedBlockingQueue, TimeUnit}

import scala.util.Using

import ba.sake.potateh.*

/** Interoperates with an independent client, with the server on virtual threads. */
class JdkClientTest extends munit.FunSuite {

  private final class Listener extends JdkWebSocket.Listener {
    val events = new LinkedBlockingQueue[String]
    private val text = new StringBuilder

    override def onText(webSocket: JdkWebSocket, data: CharSequence, last: Boolean): CompletionStage[?] = {
      text.append(data)
      if (last) {
        events.add(text.toString)
        text.clear()
      }
      webSocket.request(1)
      null
    }

    override def onClose(webSocket: JdkWebSocket, code: Int, reason: String): CompletionStage[?] = {
      events.add(s"close $code $reason")
      null
    }

    def next(): String = events.poll(5, TimeUnit.SECONDS)
  }

  test("exchanges messages and a clean close with the JDK client") {
    Using.resource(Executors.newVirtualThreadPerTaskExecutor()) { executor =>
      val config = ServerConfig.Default
        .withBindAddress(new InetSocketAddress("127.0.0.1", 0))
        .withExecutor(executor)
      val settings = WebSocketConfig.Default.withSubprotocols(Vector("chat"))
      val server = Server.start(config) { request =>
        WebSocket.upgrade(request, settings)(webSocket => webSocket.foreach(webSocket.send))
      }
      try {
        val listener = new Listener
        Using.resource(HttpClient.newHttpClient()) { client =>
          val webSocket = client
            .newWebSocketBuilder()
            .subprotocols("chat")
            .buildAsync(URI.create(s"ws://127.0.0.1:${server.address.getPort}/ws"), listener)
            .get(5, TimeUnit.SECONDS)
          assertEquals(webSocket.getSubprotocol, "chat")
          for (message <- List("hello", "", "č🥔" * 20000)) {
            webSocket.sendText(message, true).get(5, TimeUnit.SECONDS)
            assertEquals(listener.next(), message)
          }
          webSocket.sendClose(1000, "bye").get(5, TimeUnit.SECONDS)
          assertEquals(listener.next(), "close 1000 ")
        }
      } finally server.stop()
    }
  }
}
