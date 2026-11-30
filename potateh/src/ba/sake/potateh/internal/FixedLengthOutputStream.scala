package ba.sake.potateh.internal

import java.io.{IOException, OutputStream}

import scala.util.boundary

import boundary.break

/** Writes an exact response body to a caller-owned connection stream. Length zero also serves as strict no-body output:
  * nonempty writes fail, and close emits no payload or framing bytes. Successful close flushes the sink without closing
  * it. A failure requires the connection owner to abort the exchange and close the connection.
  */
private[potateh] final class FixedLengthOutputStream(
    private val output: OutputStream,
    length: Long
) extends FramedOutputStream {
  if (output == null) throw new NullPointerException("output")
  require(length >= 0, "Negative body length")

  private var remaining = length

  def isComplete: Boolean = isClosed && remaining == 0 && !failed

  override def write(value: Int): Unit = {
    checkWritable()
    if (remaining == 0) fail(new IOException("Too many response body bytes"))
    try output.write(value)
    catch { case error: IOException => fail(error) }
    remaining -= 1
  }

  override def write(buffer: Array[Byte], offset: Int, length: Int): Unit = boundary {
    Io.checkRange(buffer, offset, length)
    checkWritable()
    if (length == 0) break()
    if (length.toLong > remaining) {
      fail(new IOException("Too many response body bytes"))
    }
    try output.write(buffer, offset, length)
    catch { case error: IOException => fail(error) }
    remaining -= length
  }

  override def flush(): Unit = {
    checkWritable()
    try output.flush()
    catch { case error: IOException => fail(error) }
  }

  protected def end(flushSink: Boolean): Unit = {
    if (remaining != 0) fail(new IOException("Too few response body bytes"))
    if (flushSink) {
      try output.flush()
      catch { case error: IOException => fail(error) }
    }
  }

}
