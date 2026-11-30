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
  private val framed: InputStream = head.framing match {
    case RequestHeadParser.NoBody              => new FixedLengthInputStream(input, 0)
    case RequestHeadParser.FixedLength(length) =>
      new FixedLengthInputStream(input, length)
    case RequestHeadParser.Chunked =>
      new ChunkedInputStream(
        input,
        ChunkedInputStream.Limits(
          limits.maxChunkLineBytes,
          limits.maxChunkExtensionBytes,
          limits.maxTrailerLineBytes,
          limits.maxTrailerSectionBytes,
          limits.maxTrailerCount
        ),
        limits.maxBodyBytes
      )
  }

  private def complete: Boolean = framed match {
    case body: FixedLengthInputStream => body.isComplete
    case body: ChunkedInputStream     => body.isComplete
    case _                            => false
  }

  private val body = new RequestBody {
    private var closed = false
    override def trailers: Option[Headers] = {
      checkLifetime()
      framed match {
        case chunks: ChunkedInputStream => chunks.trailers
        case _                          => Option.when(complete)(Headers.empty)
      }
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
      if (offset < 0 || length < 0 || offset > bytes.length || length > bytes.length - offset) {
        throw new IndexOutOfBoundsException()
      }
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
        readTimeout.set(
          math.max(1L, config.timeouts.bodyReadTimeout.toMillis).toInt
        )
        operation
      }
    }
    private def guard[A](operation: => A): A = {
      try operation
      catch {
        case error: IOException =>
          failure = Some(error)
          val code = error match {
            case _: ChunkedInputStream.BodyTooLargeException => 413
            case _: SocketTimeoutException                   => 408
            case _                                           => 400
          }
          try reject(code)
          catch { case NonFatal(_) => () }
          closeSocket()
          throw error
      }
    }
  }

  def run(): Boolean = {
    try process()
    catch {
      case NonFatal(error) =>
        if (!transportFailure.contains(error)) {
          try config.onError(error)
          catch { case NonFatal(_) => () }
          try reject(500)
          catch { case NonFatal(_) => () }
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
        reject(413)
        break(false)
      case _ => ()
    }
    if (head.method == "CONNECT") {
      reject(501)
      break(false)
    }
    val expectations = HttpSyntax.listElements(headers.all("Expect")).getOrElse {
      reject(417)
      break(false)
    }
    if (expectations.exists(value => !HttpSyntax.equalsIgnoreCaseAscii(value, "100-continue"))) {
      reject(417)
      break(false)
    }
    expectContinue = expectations.nonEmpty
    val options = HttpSyntax.listElements(headers.all("Connection")).getOrElse {
      reject(400)
      break(false)
    }
    if (!HttpSyntax.areTokens(options)) {
      reject(400)
      break(false)
    }
    val persistent = !options.exists(value => HttpSyntax.equalsIgnoreCaseAscii(value, "close")) &&
      (head.version == "HTTP/1.1" || options.exists(value => HttpSyntax.equalsIgnoreCaseAscii(value, "keep-alive")))
    val version = {
      if (head.version == "HTTP/1.1") HttpVersion.Http11
      else HttpVersion.Http10
    }
    val request = new Request(
      head.method,
      head.target,
      version,
      headers,
      body,
      localAddress,
      remoteAddress,
      completion
    )
    val response = handle(request)
    failure.foreach(throw _)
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

  /** Sends the 100 Continue a waiting client needs before its body, once, unless the body is already complete. */
  private def sendContinue(flush: Boolean): Unit = {
    if (head.version == "HTTP/1.1" && !complete && !continued && expectContinue) {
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

  private def closeSocket(): Unit = try socket.close()
  catch { case _: IOException => () }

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
