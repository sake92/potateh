package ba.sake.potateh.internal

import java.io.{ByteArrayInputStream, IOException}

class ReadTimeoutTest extends munit.FunSuite {
  test("setsOnlyWhenTheValueChanges") {
    val calls = Vector.newBuilder[Int]
    val timeout = new ReadTimeout(calls += _)
    timeout.set(60000)
    timeout.set(60000)
    timeout.set(30000)
    timeout.set(30000)
    timeout.set(60000)
    assertEquals(calls.result(), Vector(60000, 30000, 60000))
  }

  test("aFailedSetIsRetried") {
    var calls = 0
    val timeout = new ReadTimeout(_ => {
      calls += 1
      if (calls == 1) throw new IOException("socket closed")
    })
    intercept[IOException](timeout.set(1000))
    timeout.set(1000)
    timeout.set(1000)
    assertEquals(calls, 2)
  }

  test("connectionInputPeeksWithoutRepeatingAnUnchangedTimeout") {
    val calls = Vector.newBuilder[Int]
    val input = new ConnectionInput(new ReadTimeout(calls += _), new ByteArrayInputStream("ab".getBytes))
    assertEquals(input.peek(5000), 'a'.toInt)
    assertEquals(input.read(), 'a'.toInt)
    assertEquals(input.peek(5000), 'b'.toInt)
    assertEquals(calls.result(), Vector(5000))
  }
}
