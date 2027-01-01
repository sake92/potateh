package ba.sake.potateh.websocket

/** A complete message; fragments are already joined. */
sealed trait WebSocketMessage

object WebSocketMessage {

  final class Text(val value: String) extends WebSocketMessage

  /** Holds `value` without copying it. */
  final class Binary(val value: Array[Byte]) extends WebSocketMessage

}
