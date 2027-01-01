package ba.sake.potateh.internal

import java.io.IOException
import java.net.Socket

import scala.util.control.NonFatal

private[potateh] object Io {

  /** Fails as `InputStream.read` and `OutputStream.write` do for a null array or a range outside it. */
  inline def checkRange(bytes: Array[Byte], offset: Int, length: Int): Unit = {
    if (bytes == null) throw new NullPointerException("buffer")
    if (offset < 0 || length < 0 || offset > bytes.length || length > bytes.length - offset) {
      throw new IndexOutOfBoundsException()
    }
  }

  /** Closes `resource`, ignoring the I/O failure of a connection that is already broken or closed. */
  def closeQuietly(resource: AutoCloseable): Unit = {
    try resource.close()
    catch { case _: IOException => () }
  }

  /** Closes `socket` at once, even while other threads are blocked on it, and discards its unsent output. */
  def abort(socket: Socket): Unit = {
    // Without this, closing a TLS socket waits for a blocked write to finish before it sends its own goodbye.
    try socket.setSoLinger(true, 0)
    catch { case _: IOException => () }
    closeQuietly(socket)
  }

  /** Runs `operation` whose nonfatal failure must not affect the caller, such as a best-effort error response or an
    * application error reporter. `operation` must not `break`: the catch would intercept it.
    */
  inline def bestEffort(inline operation: Unit): Unit = {
    try operation
    catch { case NonFatal(_) => () }
  }

  /** Milliseconds for a socket timeout or wait: rounded up, so a remaining nanosecond still waits, and at least 1. */
  def ceilMillis(nanos: Long): Long = math.max(1L, (nanos + 999999L) / 1000000L)

}
