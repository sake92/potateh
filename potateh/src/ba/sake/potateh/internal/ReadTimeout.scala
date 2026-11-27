package ba.sake.potateh.internal

import java.net.Socket

/** The connection's SO_TIMEOUT, applied lazily. `set` only records the timeout the next socket read should use;
  * `beforeRead` sends it to the socket, and only when it differs from the one already there. Every
  * `Socket.setSoTimeout` takes the socket's state lock, and most keep-alive requests are read entirely from bytes the
  * idle wait already buffered, so phases that never block (a buffered head or body) never touch the socket. Owned by
  * the connection worker.
  */
private[potateh] final class ReadTimeout(setTimeout: Int => Unit) {
  private var applied = -1
  private var wanted = -1

  def set(millis: Int): Unit = {
    wanted = millis
  }

  /** Call immediately before every blocking read from the socket. */
  def beforeRead(): Unit = {
    if (wanted != applied && wanted >= 0) {
      setTimeout(wanted)
      applied = wanted
    }
  }
}

private[potateh] object ReadTimeout {
  def apply(socket: Socket): ReadTimeout = new ReadTimeout(socket.setSoTimeout)
}
