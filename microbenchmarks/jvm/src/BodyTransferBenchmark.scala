package ba.sake.potateh

import ba.sake.potateh.internal.{ConnectionInput, FixedLengthInputStream, ReadTimeout}
import org.openjdk.jmh.annotations.*

/** A Content-Length request body streamed to an output with `transferTo`, as an echo handler does. The body comes
  * through ConnectionInput's 8 KiB buffer, as on a real connection; the source and sink are in memory.
  */
@State(Scope.Thread)
class BodyTransferBenchmark {
  @Param(Array("2", "16384", "1048576"))
  var size: Int = 0
  private var input: ConnectionInput = null
  private val sink = new CountingOutput

  @Setup def prepare(): Unit = {
    val bytes = Array.tabulate[Byte](8191)(i => (i % 251).toByte)
    input = new ConnectionInput(new ReadTimeout(_ => ()), new RepeatingInput(bytes))
  }

  @Benchmark def transferTo(): Long = new FixedLengthInputStream(input, size.toLong).transferTo(sink)
}
