package ba.sake.potateh.internal

import scala.collection.mutable.ArrayBuffer
import scala.util.control.NonFatal

/** Owned by the connection worker and shared by copies of its request. Most exchanges register no callback, so the
  * buffer exists only once one does.
  */
private[potateh] final class ResponseCompletion {
  private var callbacks: ArrayBuffer[() => Unit] = null
  private var finished = false

  def add(callback: () => Unit): Unit = {
    require(!finished, "Response processing has finished")
    if (callbacks == null) callbacks = ArrayBuffer.empty
    callbacks += callback
  }

  def finish(report: Throwable => Unit): Unit = {
    if (!finished) {
      // Set first: a callback that registers another fails instead of growing the buffer being run.
      finished = true
      val pending = callbacks
      callbacks = null
      if (pending != null) {
        var index = 0
        while (index < pending.length) {
          try pending(index)()
          catch { case NonFatal(error) => Io.bestEffort(report(error)) }
          index += 1
        }
      }
    }
  }
}
