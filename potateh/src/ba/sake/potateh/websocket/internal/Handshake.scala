package ba.sake.potateh.websocket.internal

import java.nio.charset.StandardCharsets.US_ASCII
import java.util.Base64

import scala.util.boundary

import boundary.break
import ba.sake.potateh.*

/** The opening handshake of RFC 6455, section 4.2. */
private[websocket] object Handshake {

  private val AcceptSuffix = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

  /** Everything needed to accept the upgrade, or the response that refuses it. */
  def check(
      request: Request,
      subprotocols: Vector[String]
  ): Either[Response, (headers: Headers, subprotocol: Option[String])] = boundary {
    val upgradeOffered = request.version == HttpVersion.Http11 &&
      elements(request.headers, "Connection").exists(_.equalsIgnoreCase("upgrade")) &&
      elements(request.headers, "Upgrade").exists(_.equalsIgnoreCase("websocket"))
    if (!upgradeOffered) break(Left(upgradeRequired))
    if (request.method != "GET") break(Left(Response(HttpStatus.BadRequest)))
    if (request.headers.all("Sec-WebSocket-Version") != Vector("13")) break(Left(upgradeRequired))
    val key = request.headers.all("Sec-WebSocket-Key") match {
      case Vector(value) if isKey(value) => value
      case _                             => break(Left(Response(HttpStatus.BadRequest)))
    }
    val subprotocol = elements(request.headers, "Sec-WebSocket-Protocol").find(subprotocols.contains)
    val accepted = Vector("Sec-WebSocket-Accept" -> accept(key)) ++
      subprotocol.map("Sec-WebSocket-Protocol" -> _)
    Right((headers = Headers.from(accepted), subprotocol = subprotocol))
  }

  def accept(key: String): String = {
    Base64.getEncoder.encodeToString(Sha1.digest((key + AcceptSuffix).getBytes(US_ASCII)))
  }

  private def upgradeRequired: Response = {
    Response(
      HttpStatus.UpgradeRequired,
      Headers("Upgrade" -> "websocket", "Sec-WebSocket-Version" -> "13")
    )
  }

  /** A base64-encoded 16-byte nonce. */
  private def isKey(value: String): Boolean = {
    value.length == 24 && {
      try Base64.getDecoder.decode(value).length == 16
      catch { case _: IllegalArgumentException => false }
    }
  }

  private def elements(headers: Headers, name: String): Vector[String] = {
    headers.all(name).flatMap(_.split(',')).map(_.trim).filter(_.nonEmpty)
  }

}
