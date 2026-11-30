package ba.sake.potateh.internal

import java.io.{IOException, InputStream, OutputStream}

import ba.sake.potateh.Headers

/** A request body framing on a caller-owned connection stream. The first I/O failure latches: every later read rethrows
  * it. Close neither drains unread bytes nor closes the source.
  */
private[potateh] abstract class FramedInputStream extends InputStream {
  private var closed = false
  private var failure: Option[IOException] = None

  /** Whether the whole framed body was read without failure, which permits connection reuse. */
  def isComplete: Boolean

  /** None until the body is complete; Some(empty) for bodies without trailers. */
  def trailers: Option[Headers]

  override def close(): Unit = closed = true

  protected final def failed: Boolean = failure.nonEmpty

  protected final def checkReadable(): Unit = {
    if (closed) throw new IOException("Request body stream is closed")
    failure.foreach(throw _)
  }

  protected final def fail(error: IOException): Nothing = {
    failure = Some(error)
    throw error
  }
}

private[potateh] object FramedInputStream {
  val NoTrailers: Option[Headers] = Some(Headers.empty)
}

/** A response body framing on a caller-owned connection stream. The first I/O failure latches: every later operation
  * rethrows it, and the connection owner must close the connection.
  */
private[potateh] abstract class FramedOutputStream extends OutputStream {
  private var closed = false
  private var failure: Option[IOException] = None

  /** Ends the body once: checks it is complete and writes any terminating framing, then flushes the sink only when
    * `flushSink`. Never closes the sink. Later calls do nothing.
    */
  final def finish(flushSink: Boolean): Unit = {
    if (!closed) {
      closed = true
      failure.foreach(throw _)
      end(flushSink)
    }
  }

  override def close(): Unit = finish(flushSink = true)

  /** Writes the end of the body for [[finish]], which already marked the stream closed. */
  protected def end(flushSink: Boolean): Unit

  protected final def isClosed: Boolean = closed

  protected final def failed: Boolean = failure.nonEmpty

  protected final def checkWritable(): Unit = {
    failure.foreach(throw _)
    if (closed) throw new IOException("Response body stream is closed")
  }

  protected final def fail(error: IOException): Nothing = {
    failure = Some(error)
    throw error
  }
}
