package ba.sake.potateh.websocket.internal

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.charset.{CharacterCodingException, CodingErrorAction}

private[websocket] object Utf8 {

  /** Decodes strictly; null for malformed input. */
  def decode(bytes: Array[Byte], offset: Int, length: Int): String | Null = {
    val end = offset + length
    var signs = 0
    var index = offset
    while (index < end) {
      signs |= bytes(index)
      index += 1
    }
    // ASCII only, where Latin-1 decodes the same and needs no validation.
    if (signs >= 0) new String(bytes, offset, length, ISO_8859_1)
    else {
      val decoder = UTF_8
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
      try decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString
      catch { case _: CharacterCodingException => null }
    }
  }

}
