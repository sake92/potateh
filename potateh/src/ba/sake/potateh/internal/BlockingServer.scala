package ba.sake.potateh.internal

import java.io.{BufferedOutputStream, IOException, OutputStream}
import java.net.{InetSocketAddress, ServerSocket, Socket, SocketTimeoutException}
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.{
  ConcurrentHashMap,
  Executor,
  Executors,
  RejectedExecutionException,
  ScheduledFuture,
  TimeUnit
}

import scala.jdk.CollectionConverters.*
import scala.util.boundary
import scala.util.control.NonFatal

import boundary.break
import Io.{ceilMillis, closeQuietly}
import ba.sake.potateh.*

/** One executor task per admitted connection, including queued connections. */
private[potateh] final class BlockingServer(
    listener: ServerSocket,
    config: ServerConfig,
    suppliedExecutor: Option[Executor],
    handle: Request => Response
) {

  private final class Connection(val socket: Socket) extends Runnable {
    lazy val localAddress: InetSocketAddress = {
      socket.getLocalSocketAddress().asInstanceOf[InetSocketAddress]
    }
    lazy val remoteAddress: InetSocketAddress = {
      socket.getRemoteSocketAddress().asInstanceOf[InetSocketAddress]
    }
    @volatile var phase: ConnectionPhase = ConnectionPhase.Queued
    @volatile var owner: Thread = null

    override def run(): Unit = {
      owner = Thread.currentThread()
      val admitted = phase == ConnectionPhase.Queued && running
      if (admitted) {
        phase = ConnectionPhase.Idle
        try serve(this)
        finally {
          phase = ConnectionPhase.Closed
          removeConnection(this)
          owner = null
          signalLifecycle()
        }
      } else {
        phase = ConnectionPhase.Closed
        removeConnection(this)
        closeQuietly(socket)
        owner = null
        signalLifecycle()
      }
    }

  }

  private enum State { case Running, Stopping, Stopped }

  private enum ConnectionPhase { case Queued, Idle, Active, Upgraded, Closed }

  private val flushScheduler = new FlushScheduler

  private final class ConnectionOutput(output: OutputStream, socket: Socket) extends BufferedOutputStream(output) {
    private var pending: ScheduledFuture[?] = null
    private var generation = 0L

    // Scala Native's BufferedOutputStream does not synchronize these operations.
    override def write(value: Int): Unit = synchronized {
      super.write(value)
    }

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = synchronized {
      super.write(bytes, offset, length)
    }

    override def flush(): Unit = synchronized {
      super.flush()
    }

    def arm(): Unit = synchronized {
      if (count > 0 && pending == null) {
        val armedGeneration = generation
        try pending = flushScheduler.schedule(() => flushIfCurrent(armedGeneration))
        catch {
          case _: RejectedExecutionException => flushIfPending()
        }
      }
    }

    private def flushIfCurrent(armedGeneration: Long): Unit = synchronized {
      if (generation == armedGeneration) {
        try flushIfPending()
        catch { case _: IOException => closeQuietly(socket) }
      }
    }

    def flushIfPending(): Unit = synchronized {
      stopTimer()
      if (count > 0) flush()
    }

    def stopTimer(): Unit = synchronized {
      if (pending != null) {
        pending.cancel(false)
        pending = null
        generation += 1
      }
    }
  }

  private val lifecycle = new ReentrantLock
  private val lifecycleChanged = lifecycle.newCondition()
  @volatile private var state = State.Running
  private var stopOwner: Thread = null
  private val connections = ConcurrentHashMap.newKeySet[Connection]()
  private val connectionCount = new AtomicInteger

  private val (executor, ownedExecutor) = suppliedExecutor match {
    case Some(value) => (executor = value, ownedExecutor = None)
    case None        =>
      val pool = Executors.newCachedThreadPool(task => new Thread(task, "potateh-connection"))
      (executor = pool: Executor, ownedExecutor = Some(pool))
  }

  private val writeDeadlines = Option.when(config.timeouts.writeTimeout.toNanos > 0) {
    new WriteDeadlines(config.timeouts.writeTimeout.toNanos)
  }
  private val acceptThread = new Thread(() => accept(), "potateh-accept")

  val address: InetSocketAddress = {
    listener.getLocalSocketAddress().asInstanceOf[InetSocketAddress]
  }

  def start(): Unit = {
    try {
      acceptThread.start()
    } catch {
      case error: Throwable =>
        stop()
        throw error
    }
  }

  def stop(): Unit = boundary {
    val self = Thread.currentThread()
    var interrupted = Thread.interrupted()
    val closers = new SocketClosers
    val (deadline, fromConnection, idle, upgraded) = withLifecycle {
      if (state == State.Stopped) {
        if (interrupted) self.interrupt()
        break()
      }
      if (state == State.Stopping) {
        // A worker must return to let an existing stop caller finish its exchange.
        if (anyConnection(_.owner == self) || stopOwner == self) {
          if (interrupted) self.interrupt()
          break()
        }
        while (state != State.Stopped) {
          try lifecycleChanged.await()
          catch { case _: InterruptedException => interrupted = true }
        }
        if (interrupted) self.interrupt()
        break()
      }
      state = State.Stopping
      stopOwner = self
      closeQuietly(listener)
      val idle = Vector.newBuilder[Connection]
      val upgraded = Vector.newBuilder[Connection]
      connections.asScala.foreach { connection =>
        connection.phase match {
          case ConnectionPhase.Queued =>
            connection.phase = ConnectionPhase.Closed
            closeQuietly(connection.socket)
            removeConnection(connection)
          case ConnectionPhase.Idle =>
            connection.phase = ConnectionPhase.Closed
            idle += connection
          case ConnectionPhase.Upgraded => upgraded += connection
          case _                        => ()
        }
      }
      lifecycleChanged.signalAll()
      (
        deadline = System.nanoTime() + config.timeouts.shutdownGrace.toNanos,
        fromConnection = anyConnection(_.owner == self),
        idle = idle.result(),
        upgraded = upgraded.result()
      )
    }
    try {
      // An idle connection may still be flushing its last response.
      idle.foreach(connection => closers.close(connection.socket))
      upgraded.foreach(connection => closers.run(endUpgradedInput(connection)))
      ownedExecutor.foreach(_.shutdown())
      withLifecycle {
        while (
          anyConnection(c => inExchange(c.phase) && c.owner != self) &&
          deadline - System.nanoTime() > 0
        ) {
          try lifecycleChanged.awaitNanos(deadline - System.nanoTime())
          catch { case _: InterruptedException => interrupted = true }
        }
      }
      connections.asScala.foreach(connection => closers.close(connection.socket))
      if (!closers.finish(math.max(deadline - System.nanoTime(), BlockingServer.MinCloseNanos))) {
        connections.asScala.foreach(connection => Io.abort(connection.socket))
      }
      flushScheduler.stop()
      writeDeadlines.foreach(_.stop())
      ownedExecutor match {
        case Some(pool) if !fromConnection =>
          while (!pool.isTerminated && deadline - System.nanoTime() > 0) {
            try {
              pool.awaitTermination(
                math.max(0L, deadline - System.nanoTime()),
                TimeUnit.NANOSECONDS
              )
            } catch { case _: InterruptedException => interrupted = true }
          }
        case _ =>
          // Shared executors stay open; callback stop must exclude its own task.
          withLifecycle {
            while (
              anyConnection(c => c.owner != null && c.owner != self) &&
              deadline - System.nanoTime() > 0
            ) {
              try lifecycleChanged.awaitNanos(deadline - System.nanoTime())
              catch { case _: InterruptedException => interrupted = true }
            }
          }
      }
      val ownedThreads = Vector(acceptThread)
      ownedThreads.filterNot(_ eq self).foreach { thread =>
        while (thread.isAlive && deadline - System.nanoTime() > 0) {
          try thread.join(ceilMillis(deadline - System.nanoTime()))
          catch { case _: InterruptedException => interrupted = true }
        }
      }
    } finally {
      withLifecycle {
        state = State.Stopped
        stopOwner = null
        lifecycleChanged.signalAll()
      }
      if (interrupted) self.interrupt()
    }
  }

  // TODO withLock
  private inline def withLifecycle[A](inline operation: A): A = {
    lifecycle.lock()
    try operation
    finally lifecycle.unlock()
  }

  private def signalLifecycle(): Unit = withLifecycle(lifecycleChanged.signalAll())

  private def running: Boolean = state == State.Running

  private def accept(): Unit = {
    try {
      while (running) {
        val socket = listener.accept()
        val admitted = withLifecycle {
          if (state != State.Running || connectionCount.get() >= config.maxConnections) None
          else {
            val connection = new Connection(socket)
            connections.add(connection)
            connectionCount.incrementAndGet()
            Some(connection)
          }
        }
        admitted match {
          case None             => closeQuietly(socket)
          case Some(connection) =>
            // Executors may run inline; never hold lifecycle while submitting.
            try executor.execute(connection)
            catch {
              case error: Throwable =>
                closeQuietly(socket)
                withLifecycle {
                  connection.phase = ConnectionPhase.Closed
                  removeConnection(connection)
                  lifecycleChanged.signalAll()
                }
                error match {
                  case _: RejectedExecutionException => ()
                  case _                             => throw error
                }
            }
        }
      }
    } catch {
      case _: IOException if !running => ()
      case NonFatal(_)                => stop()
    } finally {
      closeQuietly(listener)
      if (running) stop()
    }
  }

  private def serve(connection: Connection): Unit = {
    val socket = connection.socket
    val socketOutput = writeDeadlines match {
      case Some(deadlines) => deadlines.output(socket)
      case None            => socket.getOutputStream()
    }
    val output = new ConnectionOutput(socketOutput, socket)
    var flushOnExit = false
    try {
      boundary {
        socket.setTcpNoDelay(true)
        val readTimeout = ReadTimeout(socket)
        val responseHead = new ResponseHeadWriter.HeadBuffer
        val requestFields = new RequestHeadParser.FieldBuffer
        val input = new ConnectionInput(
          readTimeout,
          socket.getInputStream(),
          beforeBlockingRead = () => output.flushIfPending()
        )
        var first = true
        var reuse = true
        while (reuse && running) {
          // peek sets the read timeout for the wait before the next head.
          // Initial silent sockets are bounded by the absolute head deadline.
          val headStart = System.nanoTime()
          val initialTimeout = {
            if (first) config.timeouts.requestHeadTimeoutMillis
            else config.timeouts.idleTimeoutMillis
          }
          val next = input.peek(initialTimeout)
          if (next == -1) break()
          val deadline = {
            if (first) headStart + config.timeouts.requestHeadTimeout.toNanos
            else System.nanoTime() + config.timeouts.requestHeadTimeout.toNanos
          }
          first = false
          input.beginHeadDeadline(deadline)
          val head = try {
            RequestHeadParser.read(input, config.limits, requestFields)
          } catch {
            case error: RequestHeadParser.ParseException =>
              reject(socket, output, error.responseCode)
              break()
            case _: SocketTimeoutException =>
              reject(socket, output, HttpStatus.RequestTimeout)
              break()
          }
          input.clearHeadDeadline()
          head match {
            case None        => break()
            case Some(value) =>
              connection.phase = ConnectionPhase.Active
              if (!running) {
                connection.phase = ConnectionPhase.Closed
                signalLifecycle()
                break()
              }
              try {
                output.arm()
                val exchange = new Exchange(
                  socket,
                  readTimeout,
                  responseHead,
                  connection.localAddress,
                  connection.remoteAddress,
                  input,
                  output,
                  value,
                  config,
                  handle,
                  deferReusableFlush = true
                )
                reuse = exchange.run()
                exchange.acceptedUpgrade.foreach(serveUpgraded(connection, _, readTimeout, input, output))
              } finally {
                if (!running) {
                  try output.flushIfPending()
                  catch { case _: IOException => () }
                }
                connection.phase = ConnectionPhase.Idle
                if (!running) {
                  connection.phase = ConnectionPhase.Closed
                  signalLifecycle()
                }
              }
          }
        }
      }
      flushOnExit = true
    } catch { case NonFatal(_) => () }
    finally {
      if (flushOnExit) {
        try output.flushIfPending()
        catch { case _: IOException => () }
      }
      closeQuietly(socket)
      output.stopTimer()
    }
  }

  private def inExchange(phase: ConnectionPhase): Boolean = {
    phase == ConnectionPhase.Active || phase == ConnectionPhase.Upgraded
  }

  /** Runs the application's protocol handler on the connection worker. The caller closes the socket afterwards. */
  private def serveUpgraded(
      connection: Connection,
      upgrade: Response.Upgrade,
      readTimeout: ReadTimeout,
      input: ConnectionInput,
      output: ConnectionOutput
  ): Unit = {
    val transport = new UpgradedTransport(input, output)
    readTimeout.set(0)
    connection.phase = ConnectionPhase.Upgraded
    // stop() may have missed the phase change; both sides write their own state before reading the other's.
    if (!running) endUpgradedInput(connection)
    try {
      upgrade.handle(
        new UpgradedConnection(
          transport.input,
          transport.output,
          readTimeout.set,
          () => output.arm(),
          () => !running,
          () => Io.abort(connection.socket)
        )
      )
    } catch {
      case NonFatal(error) if transport.isFailure(error) => ()
      case NonFatal(error)                               => Io.bestEffort(config.onError(error))
    }
  }

  /** Wakes a handler blocked on input with an end of stream, leaving output open for its closing message. Sockets that
    * cannot be closed in one direction are closed entirely.
    */
  private def endUpgradedInput(connection: Connection): Unit = {
    try connection.socket.shutdownInput()
    catch { case _: IOException | _: UnsupportedOperationException => closeQuietly(connection.socket) }
  }

  private def reject(
      socket: Socket,
      output: java.io.OutputStream,
      code: Int
  ): Unit = {
    try {
      output.write(
        ResponseHeadWriter
          .prepare("GET", HttpVersion.Http11, Response(code), true)
          .bytes
      )
      output.flush()
    } finally closeQuietly(socket)
  }

  private def removeConnection(connection: Connection): Unit = {
    val removed = connections.remove(connection)
    if (removed) connectionCount.decrementAndGet()
  }

  private def anyConnection(predicate: Connection => Boolean): Boolean = connections.asScala.exists(predicate)

}

private object BlockingServer {

  /** How long the last closes may take when the shutdown grace is used up. */
  private val MinCloseNanos = TimeUnit.MILLISECONDS.toNanos(100)

}
