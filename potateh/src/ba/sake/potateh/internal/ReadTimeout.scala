package ba.sake.potateh.internal

import java.net.Socket

/** The connection's SO_TIMEOUT, set only when the value changes. Every `Socket.setSoTimeout` takes the socket's state
  * lock, and the idle, head and body timeouts repeat across requests on a connection. Owned by the connection worker.
  */
private[potateh] final class ReadTimeout(setTimeout: Int => Unit) {
  private var current = -1

  def set(millis: Int): Unit = {
    if (millis != current) {
      setTimeout(millis)
      current = millis
    }
  }
}

private[potateh] object ReadTimeout {
  def apply(socket: Socket): ReadTimeout = new ReadTimeout(socket.setSoTimeout)
}
