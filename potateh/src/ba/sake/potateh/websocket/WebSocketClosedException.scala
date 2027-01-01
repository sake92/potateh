package ba.sake.potateh.websocket

import java.io.IOException

/** A message could not be sent because the WebSocket is closed or its connection broke. */
final class WebSocketClosedException private[websocket] (cause: Throwable | Null = null)
    extends IOException("WebSocket is closed", cause)
