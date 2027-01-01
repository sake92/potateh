package ba.sake.potateh.websocket

import scala.concurrent.duration.*

final class WebSocketConfig private (
    val maxMessageBytes: Int,
    val pingInterval: FiniteDuration,
    val closeTimeout: FiniteDuration,
    val subprotocols: Vector[String]
) {
  require(maxMessageBytes > 0, s"maxMessageBytes must be at least 1 (was $maxMessageBytes)")
  require(
    pingInterval.toNanos >= 0 && pingInterval <= 1.day,
    s"pingInterval must be between zero and one day (was $pingInterval)"
  )
  require(
    closeTimeout.toNanos > 0 && closeTimeout <= 1.day,
    s"closeTimeout must be positive and at most one day (was $closeTimeout)"
  )

  /** Limits a received message, including all its fragments. A larger one closes the connection with code 1009. */
  def withMaxMessageBytes(value: Int): WebSocketConfig = copy(maxMessageBytes = value)

  /** After this long without receiving anything the server sends a Ping, and after as long again it gives up on the
    * connection. Applies while the handler is receiving. Zero disables it.
    */
  def withPingInterval(value: FiniteDuration): WebSocketConfig = copy(pingInterval = value)

  /** How long to wait for the client to confirm a close started by the server. */
  def withCloseTimeout(value: FiniteDuration): WebSocketConfig = copy(closeTimeout = value)

  /** Subprotocols the application supports. The first one in the client's order of preference is selected. */
  def withSubprotocols(value: Vector[String]): WebSocketConfig = copy(subprotocols = value)

  private def copy(
      maxMessageBytes: Int = this.maxMessageBytes,
      pingInterval: FiniteDuration = this.pingInterval,
      closeTimeout: FiniteDuration = this.closeTimeout,
      subprotocols: Vector[String] = this.subprotocols
  ): WebSocketConfig = {
    new WebSocketConfig(maxMessageBytes, pingInterval, closeTimeout, subprotocols)
  }

}

object WebSocketConfig {
  val Default: WebSocketConfig = new WebSocketConfig(
    maxMessageBytes = 1024 * 1024,
    pingInterval = 30.seconds,
    closeTimeout = 5.seconds,
    subprotocols = Vector.empty
  )
}
