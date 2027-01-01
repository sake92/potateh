package ba.sake.potateh

import java.io.{InputStream, OutputStream}

import scala.concurrent.duration.FiniteDuration

/** The raw connection after a `101 Switching Protocols` response. It is valid only during the handler passed to
  * [[Response.upgrade]]; the server closes the socket when the handler returns or fails.
  *
  * `input` belongs to the connection worker and starts with any bytes the client sent right after its request head.
  * `output` is buffered and may be used by several threads, but the caller must keep multi-write messages together.
  * Buffered output is flushed before the worker blocks reading `input`.
  */
final class UpgradedConnection private[potateh] (
    val input: InputStream,
    val output: OutputStream,
    applyReadTimeout: Int => Unit,
    armFlush: () => Unit,
    serverStopping: () => Boolean,
    dropSocket: () => Unit
) {

  /** Limits each blocking read of `input`, which then fails with a `SocketTimeoutException` and can be retried. Zero,
    * the initial value, disables it: the HTTP timeouts do not apply after the upgrade. Call it on the connection
    * worker.
    */
  def setReadTimeout(value: FiniteDuration): Unit = {
    require(
      value.toNanos >= 0 && value.toNanos <= Int.MaxValue.toLong * 1000000L,
      s"read timeout must be nonnegative and at most 2147483647 milliseconds (was $value)"
    )
    applyReadTimeout(if (value.toNanos == 0) 0 else internal.Io.ceilMillis(value.toNanos).toInt)
  }

  /** Flushes `output` within about a millisecond, so several writes can share one socket write. */
  def flushSoon(): Unit = armFlush()

  /** Whether the server is stopping. `input` then reports its end, and the handler should say goodbye in its protocol
    * and return within the shutdown grace.
    */
  def isStopping: Boolean = serverStopping()

  /** Drops the connection at once, discarding unsent output. Any thread may call it, also while others are blocked on
    * the streams: their reads and writes then fail.
    */
  def abort(): Unit = dropSocket()

}
