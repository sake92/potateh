package ba.sake.potateh.websocket

import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.locks.ReentrantLock

import scala.concurrent.duration.*
import scala.util.control.NonFatal

import ba.sake.potateh.{Request, Response, UpgradedConnection}
import internal.{Handshake, Utf8}

/** The server side of one WebSocket connection, valid while the handler passed to [[WebSocket.upgrade]] runs.
  *
  * Receive only on the thread that runs the handler. Any thread may send or close. Pings are answered, and closing is
  * confirmed, while the handler is receiving. `subprotocol` is the one selected during the handshake.
  */
final class WebSocket private (
    connection: UpgradedConnection,
    config: WebSocketConfig,
    val subprotocol: Option[String]
) {
  import WebSocket.*

  private val worker = Thread.currentThread()

  // Input state belongs to the worker.
  private val buffer = new Array[Byte](InputBufferBytes)
  private var position = 0
  private var limit = 0
  private var ended = false
  // The payload being read: a control frame, or the message so far. Its capacity may exceed its length.
  private var payload = EmptyBytes
  private var payloadLength = 0
  private var pingUnanswered = false
  private var closeDeadlineNanos = 0L

  // Keeps frames whole when several threads send, and nothing after the close frame.
  private val sending = new ReentrantLock
  private val frameHead = new Array[Byte](MaxFrameHeadBytes)
  @volatile private var closeSent = false
  @volatile private var aborted = false
  @volatile private var received: Option[CloseStatus] = None

  /** The code and reason of the client's close: 1005 if it sent none, 1006 if the connection ended without a close.
    * None until then.
    */
  def closeStatus: Option[CloseStatus] = received

  /** Waits for the next message; None once the WebSocket is closed, by either side or by a broken connection. */
  def receive(): Option[WebSocketMessage] = {
    requireWorker()
    if (aborted) end()
    if (ended || closeSent) None else nextMessage()
  }

  /** Receives messages until the WebSocket is closed. */
  def foreach(handle: WebSocketMessage => Unit): Unit = {
    var message = receive()
    while (message.isDefined) {
      handle(message.get)
      message = receive()
    }
  }

  /** Sends one text message. Throws [[WebSocketClosedException]] if the WebSocket is closed. */
  def send(text: String): Unit = sendFrame(Opcode.Text, text.getBytes(UTF_8))

  /** Sends one binary message. Throws [[WebSocketClosedException]] if the WebSocket is closed. */
  def send(bytes: Array[Byte]): Unit = sendFrame(Opcode.Binary, bytes)

  /** Sends `message` with its own type. Throws [[WebSocketClosedException]] if the WebSocket is closed. */
  def send(message: WebSocketMessage): Unit = message match {
    case text: WebSocketMessage.Text     => send(text.value)
    case binary: WebSocketMessage.Binary => send(binary.value)
  }

  /** Starts closing, unless the WebSocket is closed already. `code` must be 1000 to 1003, 1007 to 1014, or 3000 to
    * 4999, and `reason` at most 123 bytes of UTF-8. Nothing can be sent or received afterwards.
    *
    * It waits for a send in progress, which may be stuck if the client does not read; see [[abort]].
    */
  def close(code: Int = CloseCode.Normal, reason: String = ""): Unit = {
    require(CloseCode.isSendable(code), s"Invalid close code $code")
    val text = reason.getBytes(UTF_8)
    require(text.length <= MaxControlBytes - 2, "The close reason exceeds 123 bytes")
    sendClose(closePayload(code, text))
  }

  /** Drops the connection at once, without a closing handshake. Unlike [[close]] it never waits, so it can get rid of a
    * client that does not read: a blocked `send` fails with [[WebSocketClosedException]] and `receive` returns None.
    */
  def abort(): Unit = {
    aborted = true
    closeSent = true
    connection.abort()
  }

  // Receiving

  private def nextMessage(): Option[WebSocketMessage] = {
    var result: Option[WebSocketMessage] = None
    // The first frame's opcode and the message so far, while a fragmented message is incomplete.
    var messageOpcode = Opcode.Continuation
    var message = EmptyBytes
    var messageLength = 0
    while (result.isEmpty && !ended) {
      if (ensureBuffered(2)) {
        val first = buffer(position)
        val second = buffer(position + 1)
        position += 2
        val last = (first & 0x80) != 0
        val opcode = first & 0x0f
        val length = frameLength(second & 0x7f)
        if (length < 0) ()
        else if ((first & 0x70) != 0) fail(CloseCode.ProtocolError, "Reserved bits are set")
        else if ((second & 0x80) == 0) fail(CloseCode.ProtocolError, "Client frames must be masked")
        else if ((opcode & 0x08) != 0) {
          if (!last || length > MaxControlBytes) fail(CloseCode.ProtocolError, "Invalid control frame")
          else if (readPayload(EmptyBytes, 0, length.toInt)) control(opcode, takePayload())
        } else if (opcode > Opcode.Binary) fail(CloseCode.ProtocolError, "Unknown opcode")
        else if ((opcode == Opcode.Continuation) != (messageOpcode != Opcode.Continuation)) {
          fail(CloseCode.ProtocolError, "Unexpected message fragment")
        } else if (length > config.maxMessageBytes - messageLength) {
          fail(CloseCode.MessageTooBig, "Message too big")
        } else {
          if (opcode != Opcode.Continuation) messageOpcode = opcode
          if (readPayload(message, messageLength, length.toInt)) {
            if (last) result = complete(messageOpcode)
            else {
              // Control frames may come between fragments, so the message cannot stay in `payload`.
              message = payload
              messageLength = payloadLength
            }
          }
        }
      }
    }
    result
  }

  private def complete(opcode: Int): Option[WebSocketMessage] = {
    if (opcode == Opcode.Binary) Some(new WebSocketMessage.Binary(takePayload()))
    else {
      val text = Utf8.decode(payload, 0, payloadLength)
      payload = EmptyBytes
      if (text == null) {
        fail(CloseCode.InvalidPayload, "Text is not UTF-8")
        None
      } else Some(new WebSocketMessage.Text(text))
    }
  }

  private def takePayload(): Array[Byte] = {
    val result = if (payload.length == payloadLength) payload else java.util.Arrays.copyOf(payload, payloadLength)
    payload = EmptyBytes
    result
  }

  /** The payload length of a frame whose short length is `short`, or -1 once the connection ended. */
  private def frameLength(short: Int): Long = {
    val size = if (short == 126) 2 else if (short == 127) 8 else 0
    if (size == 0) short.toLong
    else if (!ensureBuffered(size)) -1L
    else {
      var length = 0L
      var index = 0
      while (index < size) {
        length = length << 8 | (buffer(position + index) & 0xff)
        index += 1
      }
      position += size
      if (length < 0) fail(CloseCode.ProtocolError, "Invalid frame length")
      length.max(-1L)
    }
  }

  /** Reads the mask and `length` bytes into `payload`, appending them to the first `prefixLength` bytes of `prefix`;
    * false once the connection ended. Capacity grows with the bytes that arrive, so a frame cannot reserve memory
    * merely by announcing a length, and doubles, so many small fragments are not copied over and over.
    */
  private def readPayload(prefix: Array[Byte], prefixLength: Int, length: Int): Boolean = {
    payload = prefix
    payloadLength = prefixLength
    ensureBuffered(4) && {
      val mask = Integer.reverseBytes(
        (buffer(position) & 0xff) << 24 | (buffer(position + 1) & 0xff) << 16 |
          (buffer(position + 2) & 0xff) << 8 | (buffer(position + 3) & 0xff)
      )
      position += 4
      val total = prefixLength + length
      reserve(prefixLength + math.min(length, InitialPayloadBytes), total)
      var done = 0
      while (done < length && ensureBuffered(1)) {
        val count = math.min(length - done, limit - position)
        reserve(payloadLength + count, total)
        val target = payload
        val start = payloadLength
        var index = 0
        while (index < count) {
          target(start + index) = (buffer(position + index) ^ (mask >>> (((done + index) & 3) << 3))).toByte
          index += 1
        }
        position += count
        payloadLength += count
        done += count
      }
      done == length
    }
  }

  /** Makes room for `required` bytes. The first allocation fits a small message exactly; `total` is the most that the
    * current frame needs.
    */
  private def reserve(required: Int, total: Int): Unit = {
    if (required > payload.length) {
      val doubled = math.min(payload.length * 2L, config.maxMessageBytes.toLong).toInt
      val capacity = {
        if (payloadLength == 0) math.min(math.max(required, doubled), total) else math.max(required, doubled)
      }
      payload = java.util.Arrays.copyOf(payload, capacity)
    }
  }

  private def control(opcode: Int, payload: Array[Byte]): Unit = opcode match {
    case Opcode.Ping =>
      // A close that is already sent forbids the Pong.
      try sendFrame(Opcode.Pong, payload)
      catch { case _: WebSocketClosedException => () }
    case Opcode.Pong  => ()
    case Opcode.Close =>
      if (payload.length == 0) {
        received = Some((code = CloseCode.NoStatus, reason = ""))
        sendClose(payload)
        ended = true
      } else if (payload.length == 1) fail(CloseCode.ProtocolError, "Invalid close frame")
      else {
        val code = (payload(0) & 0xff) << 8 | (payload(1) & 0xff)
        val reason = Utf8.decode(payload, 2, payload.length - 2)
        if (!CloseCode.isSendable(code)) fail(CloseCode.ProtocolError, "Invalid close code")
        else if (reason == null) fail(CloseCode.InvalidPayload, "The close reason is not UTF-8")
        else {
          received = Some((code = code, reason = reason))
          sendClose(closePayload(code, EmptyBytes))
          ended = true
        }
      }
    case _ => fail(CloseCode.ProtocolError, "Unknown opcode")
  }

  /** Ends the connection because of what the client sent. Nothing after it can be interpreted. */
  private def fail(code: Int, reason: String): Unit = {
    sendClose(closePayload(code, reason.getBytes(UTF_8)))
    // Closing a socket with unread input may reset it and lose the close frame, so drop what has arrived.
    try {
      var reads = 0
      while (reads < MaxDiscardReads && connection.input.available() > 0 && connection.input.read(buffer) > 0) {
        reads += 1
      }
    } catch { case _: IOException => () }
    end()
  }

  /** Ends the WebSocket without the client's close. There is nobody left to send to. */
  private def end(): Unit = {
    closeSent = true
    if (received.isEmpty) received = Some((code = CloseCode.Abnormal, reason = ""))
    ended = true
  }

  /** Buffers at least `count` bytes, a small number; false once the connection ended. */
  private def ensureBuffered(count: Int): Boolean = {
    while (limit - position < count && !ended) {
      if (position > 0) {
        System.arraycopy(buffer, position, buffer, 0, limit - position)
        limit -= position
        position = 0
      }
      fill()
    }
    !ended
  }

  private def fill(): Unit = {
    if (connection.isStopping) goAway()
    else if (closeDeadlineNanos != 0L && closeDeadlineNanos - System.nanoTime() <= 0) end()
    else {
      try {
        val count = connection.input.read(buffer, limit, buffer.length - limit)
        if (count > 0) {
          limit += count
          pingUnanswered = false
        } else if (connection.isStopping) goAway()
        else end()
      } catch {
        case _: SocketTimeoutException => silent()
        case _: IOException            => end()
      }
    }
  }

  private def silent(): Unit = {
    if (pingUnanswered || closeDeadlineNanos != 0L) end()
    else {
      pingUnanswered = true
      try sendFrame(Opcode.Ping, EmptyBytes)
      catch { case _: WebSocketClosedException => () }
    }
  }

  private def goAway(): Unit = {
    sendClose(closePayload(CloseCode.GoingAway, EmptyBytes))
    end()
  }

  // Sending

  private def sendFrame(opcode: Int, payload: Array[Byte]): Unit = {
    sending.lock()
    try {
      if (closeSent) throw new WebSocketClosedException()
      try {
        writeFrame(opcode, payload)
        // More input is waiting, so its replies can share a socket write. Blocking input reads flush too.
        if ((Thread.currentThread() eq worker) && position < limit) connection.flushSoon()
        else connection.output.flush()
      } catch {
        case error: IOException =>
          closeSent = true
          throw new WebSocketClosedException(error)
      }
    } finally sending.unlock()
  }

  /** Sends the one close frame of this side. Broken connections are closed already. */
  private def sendClose(payload: Array[Byte]): Unit = {
    sending.lock()
    try {
      if (!closeSent) {
        closeSent = true
        writeFrame(Opcode.Close, payload)
        connection.output.flush()
      }
    } catch { case _: IOException => () }
    finally sending.unlock()
  }

  private def writeFrame(opcode: Int, payload: Array[Byte]): Unit = {
    val length = payload.length
    frameHead(0) = (0x80 | opcode).toByte
    val headLength = {
      if (length <= MaxControlBytes) {
        frameHead(1) = length.toByte
        2
      } else if (length <= 0xffff) {
        frameHead(1) = 126
        frameHead(2) = (length >>> 8).toByte
        frameHead(3) = length.toByte
        4
      } else {
        frameHead(1) = 127
        var index = 0
        while (index < 8) {
          frameHead(2 + index) = (length.toLong >>> (56 - 8 * index)).toByte
          index += 1
        }
        10
      }
    }
    connection.output.write(frameHead, 0, headLength)
    connection.output.write(payload, 0, length)
  }

  // Lifetime

  private def serve(handle: WebSocket => Unit): Unit = {
    connection.setReadTimeout(config.pingInterval)
    try {
      handle(this)
      close()
      awaitClose()
    } catch {
      // The client left, or another thread closed, while the handler was sending.
      case _: WebSocketClosedException => awaitClose()
      case NonFatal(error)             =>
        close(CloseCode.InternalError)
        awaitClose()
        throw error
    } finally {
      closeSent = true
      ended = true
    }
  }

  /** Discards messages until the client confirms the close, so that it receives ours before the socket closes. */
  private def awaitClose(): Unit = {
    if (!ended) {
      closeDeadlineNanos = System.nanoTime() + config.closeTimeout.toNanos
      connection.setReadTimeout(config.closeTimeout)
      while (!ended) nextMessage()
    }
  }

  private def requireWorker(): Unit = {
    if (Thread.currentThread() ne worker) {
      throw new IllegalStateException("Receive on the thread that runs the WebSocket handler")
    }
  }

}

object WebSocket {

  type CloseStatus = (code: Int, reason: String)

  /** Answers an opening handshake. `handle` runs after the upgrade, on the connection's worker, and the WebSocket
    * closes when it returns (code 1000) or throws (code 1011, and the failure is reported through
    * `ServerConfig.onError`).
    *
    * Requests that are not a valid handshake get a 400 or 426 response. Browsers let any site open a WebSocket and send
    * the user's cookies with it, so applications that rely on cookies must check the `Origin` header first.
    */
  def upgrade(request: Request, config: WebSocketConfig = WebSocketConfig.Default)(
      handle: WebSocket => Unit
  ): Response = {
    Handshake.check(request, config.subprotocols) match {
      case Left(refusal)   => refusal
      case Right(accepted) =>
        Response.upgrade("websocket", accepted.headers) { connection =>
          new WebSocket(connection, config, accepted.subprotocol).serve(handle)
        }
    }
  }

  private val InputBufferBytes = 8192
  private val InitialPayloadBytes = 8192
  private val MaxDiscardReads = 16
  private val MaxControlBytes = 125
  private val MaxFrameHeadBytes = 10
  private val EmptyBytes = Array.emptyByteArray

  private object Opcode {
    final val Continuation = 0x0
    final val Text = 0x1
    final val Binary = 0x2
    final val Close = 0x8
    final val Ping = 0x9
    final val Pong = 0xa
  }

  private object CloseCode {
    final val Normal = 1000
    final val GoingAway = 1001
    final val ProtocolError = 1002
    final val NoStatus = 1005
    final val Abnormal = 1006
    final val InvalidPayload = 1007
    final val MessageTooBig = 1009
    final val InternalError = 1011

    /** Codes that may appear in a close frame; 1004 to 1006 and 1015 are reserved. */
    def isSendable(code: Int): Boolean = {
      (code >= 1000 && code <= 1003) || (code >= 1007 && code <= 1014) || (code >= 3000 && code <= 4999)
    }
  }

  private def closePayload(code: Int, reason: Array[Byte]): Array[Byte] = {
    val payload = new Array[Byte](2 + reason.length)
    payload(0) = (code >>> 8).toByte
    payload(1) = code.toByte
    System.arraycopy(reason, 0, payload, 2, reason.length)
    payload
  }

}
