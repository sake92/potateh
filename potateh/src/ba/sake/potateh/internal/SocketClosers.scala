package ba.sake.potateh.internal

import java.net.Socket
import java.util.concurrent.{Executors, TimeUnit}

/** Closes sockets for a stopping server without making it wait: closing a TLS socket sends a goodbye, which waits for
  * any write in progress, and that one never finishes if the client does not read.
  */
private[potateh] final class SocketClosers {

  // Grows only while closes are blocked.
  private val threads = Executors.newCachedThreadPool { task =>
    val thread = new Thread(task, "potateh-socket-closer")
    thread.setDaemon(true)
    thread
  }

  def run(operation: => Unit): Unit = threads.execute(() => operation)

  def close(socket: Socket): Unit = run(Io.closeQuietly(socket))

  /** Waits for the operations submitted so far; false if some are still blocked after `timeoutNanos`. */
  def finish(timeoutNanos: Long): Boolean = {
    threads.shutdown()
    val deadline = System.nanoTime() + timeoutNanos
    var interrupted = false
    while (!threads.isTerminated && deadline - System.nanoTime() > 0) {
      try threads.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
      catch { case _: InterruptedException => interrupted = true }
    }
    if (interrupted) Thread.currentThread().interrupt()
    threads.isTerminated
  }

}
