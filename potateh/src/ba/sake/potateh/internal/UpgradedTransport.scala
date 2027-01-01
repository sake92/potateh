package ba.sake.potateh.internal

import java.io.{IOException, InputStream, OutputStream}

/** The streams of an upgraded connection. They remember their own failures, which mean ordinary disconnects, so those
  * can be told apart from application errors.
  */
private[potateh] final class UpgradedTransport(source: InputStream, sink: OutputStream) {
  // Several threads may write.
  @volatile private var failure: IOException = null

  def isFailure(error: Throwable): Boolean = failure != null && (error eq failure)

  private def record(error: IOException): Nothing = {
    failure = error
    throw error
  }

  val input: InputStream = new InputStream {
    override def read(): Int = {
      try source.read()
      catch { case error: IOException => record(error) }
    }

    override def read(bytes: Array[Byte], offset: Int, length: Int): Int = {
      try source.read(bytes, offset, length)
      catch { case error: IOException => record(error) }
    }

    override def available(): Int = {
      try source.available()
      catch { case error: IOException => record(error) }
    }

    override def close(): Unit = source.close()
  }

  val output: OutputStream = new OutputStream {
    override def write(value: Int): Unit = {
      try sink.write(value)
      catch { case error: IOException => record(error) }
    }

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = {
      try sink.write(bytes, offset, length)
      catch { case error: IOException => record(error) }
    }

    override def flush(): Unit = {
      try sink.flush()
      catch { case error: IOException => record(error) }
    }

    override def close(): Unit = sink.close()
  }
}
