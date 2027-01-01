package ba.sake.potateh.websocket.internal

/** SHA-1, which the opening handshake requires but not for security. Scala Native's `MessageDigest` would make every
  * application link OpenSSL.
  */
private[websocket] object Sha1 {

  def digest(message: Array[Byte]): Array[Byte] = {
    // Padding: a one bit, zeros, and the bit length in the last 8 bytes of a 64-byte block.
    val padded = new Array[Byte]((message.length + 8) / 64 * 64 + 64)
    System.arraycopy(message, 0, padded, 0, message.length)
    padded(message.length) = 0x80.toByte
    putLong(padded, padded.length - 8, message.length * 8L)

    val words = new Array[Int](80)
    var h0 = 0x67452301
    var h1 = 0xefcdab89
    var h2 = 0x98badcfe
    var h3 = 0x10325476
    var h4 = 0xc3d2e1f0
    var block = 0
    while (block < padded.length) {
      var index = 0
      while (index < 16) {
        val at = block + index * 4
        words(index) = (padded(at) & 0xff) << 24 | (padded(at + 1) & 0xff) << 16 |
          (padded(at + 2) & 0xff) << 8 | (padded(at + 3) & 0xff)
        index += 1
      }
      while (index < 80) {
        words(index) = Integer.rotateLeft(
          words(index - 3) ^ words(index - 8) ^ words(index - 14) ^ words(index - 16),
          1
        )
        index += 1
      }
      var a = h0
      var b = h1
      var c = h2
      var d = h3
      var e = h4
      index = 0
      while (index < 80) {
        val mixed = {
          if (index < 20) ((b & c) | (~b & d)) + 0x5a827999
          else if (index < 40) (b ^ c ^ d) + 0x6ed9eba1
          else if (index < 60) ((b & c) | (b & d) | (c & d)) + 0x8f1bbcdc
          else (b ^ c ^ d) + 0xca62c1d6
        }
        val next = Integer.rotateLeft(a, 5) + mixed + e + words(index)
        e = d
        d = c
        c = Integer.rotateLeft(b, 30)
        b = a
        a = next
        index += 1
      }
      h0 += a
      h1 += b
      h2 += c
      h3 += d
      h4 += e
      block += 64
    }
    val result = new Array[Byte](20)
    putInt(result, 0, h0)
    putInt(result, 4, h1)
    putInt(result, 8, h2)
    putInt(result, 12, h3)
    putInt(result, 16, h4)
    result
  }

  private def putInt(bytes: Array[Byte], at: Int, value: Int): Unit = {
    bytes(at) = (value >>> 24).toByte
    bytes(at + 1) = (value >>> 16).toByte
    bytes(at + 2) = (value >>> 8).toByte
    bytes(at + 3) = value.toByte
  }

  private def putLong(bytes: Array[Byte], at: Int, value: Long): Unit = {
    putInt(bytes, at, (value >>> 32).toInt)
    putInt(bytes, at + 4, value.toInt)
  }

}
