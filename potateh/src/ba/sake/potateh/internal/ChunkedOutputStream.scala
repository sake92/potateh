package ba.sake.potateh.internal

import java.io.{IOException, OutputStream}
import java.nio.charset.StandardCharsets.US_ASCII

import scala.util.boundary

import boundary.break

/** Emits one chunk per nonempty write on a caller-owned connection stream. Close terminates the body and flushes
  * without closing the sink.
  */
private[potateh] final class ChunkedOutputStream(
    private val output: OutputStream
) extends FramedOutputStream {
  if (output == null) throw new NullPointerException("output")

  import ChunkedOutputStream.*

  /** The chunk-size line, filled from the end: up to 8 hex digits, then the CRLF that stays in place. */
  private val sizeLine = Array.fill[Byte](10)('\r'.toByte)
  sizeLine(9) = '\n'.toByte
  private var complete = false

  def isComplete: Boolean = complete

  override def write(value: Int): Unit = {
    checkWritable()
    try {
      output.write(singleHeader)
      output.write(value)
      output.write(delimiter)
    } catch { case error: IOException => fail(error) }
  }

  override def write(buffer: Array[Byte], offset: Int, length: Int): Unit = boundary {
    Io.checkRange(buffer, offset, length)
    checkWritable()
    if (length == 0) break()
    try {
      writeSizeLine(length)
      output.write(buffer, offset, length)
      output.write(delimiter)
    } catch { case error: IOException => fail(error) }
  }

  override def flush(): Unit = {
    checkWritable()
    try output.flush()
    catch { case error: IOException => fail(error) }
  }

  /** Writes the size line for a positive `size`, in lowercase hex as `Integer.toHexString` would. */
  private def writeSizeLine(size: Int): Unit = {
    var start = 8
    var rest = size
    while (rest != 0) {
      start -= 1
      sizeLine(start) = HexDigits(rest & 0xf)
      rest >>>= 4
    }
    output.write(sizeLine, start, sizeLine.length - start)
  }

  protected def end(flushSink: Boolean): Unit = {
    try {
      output.write(ending)
      if (flushSink) output.flush()
      complete = true
    } catch { case error: IOException => fail(error) }
  }

}

private object ChunkedOutputStream {
  private val HexDigits = "0123456789abcdef".getBytes(US_ASCII)
  private val delimiter = "\r\n".getBytes(US_ASCII)
  private val singleHeader = "1\r\n".getBytes(US_ASCII)
  private val ending = "0\r\n\r\n".getBytes(US_ASCII)
}
