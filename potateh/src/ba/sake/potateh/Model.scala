package ba.sake.potateh

import java.io.{InputStream, OutputStream}
import java.net.InetSocketAddress

enum HttpVersion(val wire: String) {

  case Http10 extends HttpVersion("HTTP/1.0")

  case Http11 extends HttpVersion("HTTP/1.1")

}

final class Request private[potateh] (
    val method: String,
    val target: String,
    val version: HttpVersion,
    val headers: Headers,
    val body: RequestBody,
    val localAddress: InetSocketAddress,
    val remoteAddress: InetSocketAddress,
    private val completion: internal.ResponseCompletion
) {

  /** Raw URI path, without percent-decoding. Absent for asterisk and CONNECT authority targets. An absolute target
    * without a path has an empty path. Manually constructed requests must have a valid target.
    */
  lazy val rawPath: Option[String] = {
    if (target == "*" || method == "CONNECT") None
    else if (target.startsWith("/")) {
      val separator = target.indexOf('?')
      Some(if (separator < 0) target else target.substring(0, separator))
    } else Option(java.net.URI.create(target).getRawPath)
  }

  /** Raw query without the question mark, preserving the distinction between absent and empty. */
  lazy val rawQuery: Option[String] = {
    if (target == "*" || method == "CONNECT") None
    else if (target.startsWith("/")) {
      val separator = target.indexOf('?')
      if (separator < 0) None else Some(target.substring(separator + 1))
    } else Option(java.net.URI.create(target).getRawQuery)
  }

  /** Registers cleanup on the connection worker after response processing, including failures and skipped bodies.
    * Register during the handler or body writer. Each registration runs once, in registration order, after output
    * flushing (or its failure). Nonfatal cleanup failures are reported through ServerConfig.onError and do not skip
    * other callbacks. Request copies share the same lifecycle. This does not imply client receipt of the response.
    */
  def onResponseComplete(cleanup: => Unit): Unit = completion.add(() => cleanup)

  def withMethod(value: String): Request = {
    copy(method = value)
  }

  def withTarget(value: String): Request = {
    copy(target = value)
  }

  def withVersion(value: HttpVersion): Request = {
    copy(version = value)
  }

  def withHeaders(value: Headers): Request = {
    copy(headers = value)
  }

  def withBody(value: RequestBody): Request = {
    copy(body = value)
  }

  def withLocalAddress(value: InetSocketAddress): Request = {
    copy(localAddress = value)
  }

  def withRemoteAddress(value: InetSocketAddress): Request = {
    copy(remoteAddress = value)
  }

  private def copy(
      method: String = this.method,
      target: String = this.target,
      version: HttpVersion = this.version,
      headers: Headers = this.headers,
      body: RequestBody = this.body,
      localAddress: InetSocketAddress = this.localAddress,
      remoteAddress: InetSocketAddress = this.remoteAddress
  ): Request = {
    new Request(
      method,
      target,
      version,
      headers,
      body,
      localAddress,
      remoteAddress,
      completion
    )
  }

}

object Request {

  def apply(
      method: String,
      target: String,
      version: HttpVersion,
      headers: Headers,
      body: RequestBody,
      localAddress: InetSocketAddress,
      remoteAddress: InetSocketAddress
  ): Request = {
    new Request(method, target, version, headers, body, localAddress, remoteAddress, new internal.ResponseCompletion)
  }

}

final class Response private (
    val status: Int,
    val headers: Headers,
    val body: ResponseBody,
    private[potateh] val upgrade: Option[Response.Upgrade]
) {
  require(status >= 100 && status < 600, s"status must be between 100 and 599 (was $status)")

  def withStatus(value: Int): Response = {
    copy(status = value)
  }

  def withHeaders(value: Headers): Response = {
    copy(headers = value)
  }

  def withBody(value: ResponseBody): Response = {
    copy(body = value)
  }

  private def copy(
      status: Int = this.status,
      headers: Headers = this.headers,
      body: ResponseBody = this.body
  ): Response = {
    new Response(
      status,
      headers,
      body,
      upgrade
    )
  }

}

object Response {

  private[potateh] final class Upgrade(val protocol: String, val handle: UpgradedConnection => Unit)

  def apply(
      status: Int = 200,
      headers: Headers = Headers.empty,
      body: ResponseBody = ResponseBody.Empty
  ): Response = {
    new Response(status, headers, body, None)
  }

  /** A `101 Switching Protocols` response. Once it is sent the exchange is complete, and `handle` owns the connection
    * on the same worker until it returns; the server then closes the connection.
    *
    * The request must offer `protocol` in its `Upgrade` header over HTTP/1.1, and its body must be fully read. The
    * server adds the `Upgrade` and `Connection` headers. The connection keeps its `maxConnections` slot.
    */
  def upgrade(protocol: String, headers: Headers = Headers.empty)(handle: UpgradedConnection => Unit): Response = {
    new Response(HttpStatus.SwitchingProtocols, headers, ResponseBody.Empty, Some(new Upgrade(protocol, handle)))
  }

}

/** Available only during the callback and its response writer. Close does not drain.
  */
abstract class RequestBody private[potateh] () extends InputStream {

  /** None until the framed body is complete; Some(empty) for bodies without trailers.
    */
  def trailers: Option[Headers]

}

sealed trait ResponseBody

object ResponseBody {

  case object Empty extends ResponseBody

  final class Bytes private[ResponseBody] (
      private[potateh] val value: Array[Byte]
  ) extends ResponseBody

  /** Takes ownership of `value` without copying it. Do not modify the array after passing it in; the server writes it
    * as it is when the response is sent.
    */
  def bytes(value: Array[Byte]): ResponseBody = new Bytes(value)

  final class Writer private (
      val length: Option[Long],
      val write: OutputStream => Unit
  ) extends ResponseBody {
    require(length.forall(_ >= 0), "Negative response length")

    def withLength(value: Option[Long]): Writer = new Writer(value, write)

    def withWrite(value: OutputStream => Unit): Writer = new Writer(length, value)

  }

  object Writer {

    def apply(length: Option[Long] = None)(write: OutputStream => Unit): Writer = {
      new Writer(length, write)
    }

  }

}
