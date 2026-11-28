package ba.sake.potateh.internal

import java.io.{IOException, InputStream, OutputStream}
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets.ISO_8859_1

/** Buffers connection reads so request-head parsing does not perform one socket read and two clock reads per byte.
  * Bytes read ahead remain available to the request body and subsequent pipelined requests.
  */
private[potateh] final class ConnectionInput(
    readTimeout: ReadTimeout,
    source: InputStream,
    capacity: Int = 8192,
    beforeBlockingRead: () => Unit = () => ()
) extends InputStream {
  require(capacity > 0)

  private val buffer = new Array[Byte](capacity)
  private var position = 0
  private var limit = 0
  private var deadlineNanos = 0L

  /** The next byte without consuming it, waiting at most `timeoutMillis` for it when nothing is buffered. */
  def peek(timeoutMillis: Int): Int = {
    readTimeout.set(timeoutMillis)
    deadlineNanos = 0L
    if (ensureBuffered()) buffer(position) & 0xff else -1
  }

  def beginHeadDeadline(deadlineNanos: Long): Unit = {
    this.deadlineNanos = deadlineNanos
  }

  def clearHeadDeadline(): Unit = {
    deadlineNanos = 0L
  }

  override def read(): Int = {
    if (!ensureBuffered()) -1
    else {
      val value = buffer(position) & 0xff
      position += 1
      value
    }
  }

  override def read(bytes: Array[Byte], offset: Int, length: Int): Int = {
    if (offset < 0 || length < 0 || offset > bytes.length || length > bytes.length - offset) {
      throw new IndexOutOfBoundsException()
    }
    if (length == 0) 0
    else if (position < limit) {
      val count = math.min(length, limit - position)
      System.arraycopy(buffer, position, bytes, offset, count)
      position += count
      count
    } else {
      beforeBlockingRead()
      readTimeout.beforeRead()
      source.read(bytes, offset, length)
    }
  }

  /** The line whose first byte the preceding `read()` returned, when its CRLF is already buffered and its content is at
    * most `maximum` bytes. Consumes through the CRLF and decodes Latin-1, as one `toChar` per byte would. Returns null
    * without consuming anything otherwise, including at a bare LF, so the caller's byte loop handles every edge and
    * error case.
    */
  def bufferedLine(first: Int, maximum: Int): String | Null = {
    val start = position - 1
    if (start < 0 || (buffer(start) & 0xff) != first) null
    else {
      // A CR at start + maximum still ends a line of exactly `maximum` bytes.
      val end = math.min(limit, start.toLong + maximum + 1).toInt
      var index = position
      while (index < end && buffer(index) != '\r' && buffer(index) != '\n') index += 1
      if (index < end && index + 1 < limit && buffer(index) == '\r' && buffer(index + 1) == '\n') {
        val line = new String(buffer, start, index - start, ISO_8859_1)
        position = index + 2
        line
      } else null
    }
  }

  /** Bytes read ahead and not yet consumed. */
  def buffered: Int = limit - position

  /** Refills the empty buffer with one source read, as `read()` would; false at EOF. */
  def fill(): Boolean = ensureBuffered()

  /** Writes up to `maximum` buffered bytes straight from the buffer to `out`, then consumes them. Bytes stay unconsumed
    * if `out` fails.
    */
  def writeBuffered(out: OutputStream, maximum: Int): Int = {
    val count = math.min(maximum, limit - position)
    if (count > 0) {
      out.write(buffer, position, count)
      position += count
    }
    count
  }

  override def skip(count: Long): Long = {
    if (count <= 0) 0L
    else if (position < limit) {
      val skipped = math.min(count, (limit - position).toLong)
      position += skipped.toInt
      skipped
    } else {
      beforeBlockingRead()
      readTimeout.beforeRead()
      source.skip(count)
    }
  }

  override def available(): Int = {
    val buffered = limit - position
    math.min(Int.MaxValue, buffered + source.available())
  }

  override def close(): Unit = source.close()

  private def ensureBuffered(): Boolean = {
    if (position < limit) true
    else {
      checkDeadline()
      beforeBlockingRead()
      readTimeout.beforeRead()
      val count = source.read(buffer, 0, buffer.length)
      if (count < 0) false
      else if (count == 0) ensureBuffered()
      else {
        position = 0
        limit = count
        true
      }
    }
  }

  private def checkDeadline(): Unit = {
    if (deadlineNanos != 0L) {
      val remaining = deadlineNanos - System.nanoTime()
      if (remaining <= 0) {
        throw new SocketTimeoutException("Request head deadline exceeded")
      }
      readTimeout.set(math.max(1L, (remaining + 999999L) / 1000000L).toInt)
    }
  }
}
