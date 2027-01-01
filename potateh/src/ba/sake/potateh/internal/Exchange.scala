package ba.sake.potateh.internal

import java.io.{IOException, InputStream, OutputStream}
import java.net.{InetSocketAddress, Socket, SocketTimeoutException}
import java.nio.charset.StandardCharsets.US_ASCII

import scala.util.boundary
import scala.util.control.NonFatal

import boundary.break
import ba.sake.potateh.*

/** All mutable exchange state belongs to its connection worker. */
private[potateh] final class Exchange(
    socket: Socket,
    readTimeout: ReadTimeout,
    responseHead: ResponseHeadWriter.HeadBuffer,
    localAddress: InetSocketAddress,
    remoteAddress: InetSocketAddress,
    input: InputStream,
    output: OutputStream,
    head: RequestHeadParser.RequestHead,
    config: ServerConfig,
    handle: Request => Response,
    deferReusableFlush: Boolean = false
) {
  // Shared with the request. Without a request it has no callbacks, so finishing it does nothing.
  private val completion = new ResponseCompletion
  private var committed = false
  private var accepted: Option[Response.Upgrade] = None
  private var failure: Option[IOException] = None
  private var transportFailure: Option[IOException] = None
  private var live = true
  private var continued = false
  private var expectContinue = false
  private val headers = Headers.trusted(head.headers)
  private val limits = config.limits

  private final class TransportOutput extends OutputStream {
    override def write(value: Int): Unit = {
      try output.write(value)
      catch { case error: IOException => record(error) }
    }

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = {
      try output.write(bytes, offset, length)
      catch { case error: IOException => record(error) }
    }

    override def flush(): Unit = {
      try output.flush()
      catch { case error: IOException => record(error) }
    }

    private def record(error: IOException): Nothing = {
      transportFailure = Some(error)
      throw error
    }
  }

  private val transport = new TransportOutput()
  private val framed: FramedInputStream = head.framing match {
    case RequestHeadParser.NoBody              => new FixedLengthInputStream(input, 0)
    case RequestHeadParser.FixedLength(length) =>
      new FixedLengthInputStream(input, length)
    case RequestHeadParser.Chunked =>
      new ChunkedInputStream(input, limits)
  }

  private def complete: Boolean = framed.isComplete

  private val body = new RequestBody {
    private var closed = false
    override def trailers: Option[Headers] = {
      checkLifetime()
      framed.trailers
    }
    override def read(): Int = consume(framed.read())
    override def readAllBytes(): Array[Byte] = consume(framed.readAllBytes())
    override def transferTo(out: OutputStream): Long = {
      if (out == null) throw new NullPointerException("out")
      // A failure of `out` is the caller's, not a request-body error: it must escape consume's 400 handling.
      try consume(framed.transferTo(new Exchange.TaggedOutput(out)))
      catch { case failure: Exchange.OutputFailure => throw failure.cause }
    }
    override def readNBytes(length: Int): Array[Byte] = {
      if (length < 0) throw new IllegalArgumentException("length < 0")
      if (length == 0) {
        check()
        Array.emptyByteArray
      } else consume(framed.readNBytes(length))
    }
    override def read(bytes: Array[Byte], offset: Int, length: Int): Int = {
      Io.checkRange(bytes, offset, length)
      if (length == 0) {
        check()
        0
      } else consume(framed.read(bytes, offset, length))
    }
    override def skip(count: Long): Long = if (count <= 0) {
      check()
      0L
    } else consume(framed.skip(count))
    override def available(): Int = {
      check()
      guard(framed.available())
    }
    override def close(): Unit = {
      closed = true
      framed.close()
    }
    private def checkLifetime(): Unit = {
      if (!live) throw new IOException("Request body escaped its exchange")
    }
    private def check(): Unit = {
      checkLifetime()
      failure.foreach(throw _)
      if (closed) throw new IOException("Request body is closed")
    }
    private def consume[A](operation: => A): A = {
      check()
      guard {
        if (!committed) sendContinue(flush = true)
        readTimeout.set(config.timeouts.bodyReadTimeoutMillis)
        operation
      }
    }
    private def guard[A](operation: => A): A = {
      try operation
      catch {
        case error: IOException =>
          failure = Some(error)
          val code = error match {
            case _: ChunkedInputStream.BodyTooLargeException => HttpStatus.ContentTooLarge
            case _: SocketTimeoutException                   => HttpStatus.RequestTimeout
            case _                                           => HttpStatus.BadRequest
          }
          Io.bestEffort(reject(code))
          Io.closeQuietly(socket)
          throw error
      }
    }
  }

  /** The upgrade that takes over the connection, once its 101 response is sent. */
  def acceptedUpgrade: Option[Response.Upgrade] = accepted

  /** Whether the connection can serve another request. */
  def run(): Boolean = {
    try process()
    catch {
      case NonFatal(error) =>
        if (!transportFailure.contains(error)) {
          Io.bestEffort(config.onError(error))
          Io.bestEffort(reject(HttpStatus.InternalServerError))
        }
        false
    } finally {
      live = false
      try body.close()
      finally completion.finish(config.onError)
    }
  }

  private def process(): Boolean = boundary {
    head.framing match {
      case RequestHeadParser.FixedLength(size) if limits.maxBodyBytes.exists(size > _) =>
        reject(HttpStatus.ContentTooLarge)
        break(false)
      case _ => ()
    }
    if (head.method == "CONNECT") {
      reject(HttpStatus.NotImplemented)
      break(false)
    }
    val expectations = HttpSyntax.listElements(headers.all("Expect")).getOrElse {
      reject(HttpStatus.ExpectationFailed)
      break(false)
    }
    if (expectations.exists(value => !HttpSyntax.equalsIgnoreCaseAscii(value, "100-continue"))) {
      reject(HttpStatus.ExpectationFailed)
      break(false)
    }
    expectContinue = expectations.nonEmpty
    val options = HttpSyntax.listElements(headers.all("Connection")).getOrElse {
      reject(HttpStatus.BadRequest)
      break(false)
    }
    if (!HttpSyntax.areTokens(options)) {
      reject(HttpStatus.BadRequest)
      break(false)
    }
    def hasOption(option: String): Boolean = options.exists(value => HttpSyntax.equalsIgnoreCaseAscii(value, option))
    val persistent = !hasOption("close") && (head.version == HttpVersion.Http11 || hasOption("keep-alive"))
    val request = new Request(
      head.method,
      head.target,
      head.version,
      headers,
      body,
      localAddress,
      remoteAddress,
      completion
    )
    val response = handle(request)
    failure.foreach(throw _)
    if (response.status == HttpStatus.SwitchingProtocols) {
      switchProtocols(response, connectionUpgrade = hasOption("upgrade"))
      break(false)
    }
    require(response.upgrade.isEmpty, "An upgrade response must keep status 101")
    // A writer may still consume the body, so an unread body does not announce closure yet: reuse is decided after the
    // writer, and a body it leaves unread closes the connection without a Connection: close. Other bodies cannot read
    // it, so the head announces the closure.
    val writer = response.body.isInstanceOf[ResponseBody.Writer]
    val prepared = ResponseHeadWriter.prepareInto(
      head.method,
      head.version,
      response,
      !persistent || (!complete && !writer),
      responseHead
    )
    // The writer can read the body only after the final head, so the client waiting on 100-continue must get it first.
    if (writer) sendContinue(flush = false)
    committed = true
    responseHead.writeTo(transport)
    ResponseHeadWriter.writeBody(
      transport,
      response.body,
      prepared.framing,
      deferFixedLengthFlush = deferReusableFlush && persistent && !prepared.closes
    )
    failure.foreach(throw _)
    val keepOpen = persistent && !prepared.closes && complete
    if (!keepOpen || !deferReusableFlush) transport.flush()
    keepOpen
  }

  private def switchProtocols(response: Response, connectionUpgrade: Boolean): Unit = {
    val upgrade = response.upgrade.getOrElse(throw new IllegalArgumentException("101 requires Response.upgrade"))
    val offered = HttpSyntax.listElements(headers.all("Upgrade")).getOrElse(Vector.empty)
    require(
      head.version == HttpVersion.Http11 && connectionUpgrade &&
        offered.exists(HttpSyntax.equalsIgnoreCaseAscii(_, upgrade.protocol)),
      s"The request does not offer an upgrade to ${upgrade.protocol}"
    )
    require(response.body == ResponseBody.Empty, "A 101 response has no body")
    // Unread body bytes would be taken for the new protocol.
    require(complete, "The request body must be fully read before an upgrade")
    ResponseHeadWriter.prepareUpgradeInto(upgrade.protocol, response.headers, responseHead)
    committed = true
    responseHead.writeTo(transport)
    transport.flush()
    accepted = response.upgrade
  }

  /** Sends the 100 Continue a waiting client needs before its body, once, unless the body is already complete. */
  private def sendContinue(flush: Boolean): Unit = {
    if (head.version == HttpVersion.Http11 && !complete && !continued && expectContinue) {
      output.write(Exchange.Continue)
      if (flush) output.flush()
      continued = true
    }
  }

  private def reject(code: Int): Unit = {
    if (!committed) {
      ResponseHeadWriter.prepareInto("GET", head.version, Response(code), true, responseHead)
      committed = true
      responseHead.writeTo(transport)
      transport.flush()
    }
  }

}

private object Exchange {

  private val Continue = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(US_ASCII)

  /** An IOException of the caller's output during `transferTo`, carried past the request-body error handling. */
  final class OutputFailure(val cause: IOException) extends RuntimeException(cause)

  final class TaggedOutput(out: OutputStream) extends OutputStream {
    override def write(value: Int): Unit = {
      try out.write(value)
      catch { case error: IOException => throw new OutputFailure(error) }
    }

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = {
      try out.write(bytes, offset, length)
      catch { case error: IOException => throw new OutputFailure(error) }
    }

    override def flush(): Unit = {
      try out.flush()
      catch { case error: IOException => throw new OutputFailure(error) }
    }
  }

}
