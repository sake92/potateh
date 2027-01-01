package ba.sake.potateh.websocket.internal

import java.nio.charset.StandardCharsets.US_ASCII

class Sha1Test extends munit.FunSuite {
  private def hex(text: String): String = {
    Sha1.digest(text.getBytes(US_ASCII)).map(byte => f"${byte & 0xff}%02x").mkString
  }

  test("matches published digests, including padding boundaries") {
    assertEquals(hex(""), "da39a3ee5e6b4b0d3255bfef95601890afd80709")
    assertEquals(hex("abc"), "a9993e364706816aba3e25717850c26c9cd0d89d")
    assertEquals(
      hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
      "84983e441c3bd26ebaae4aa1f95129e5e54670f1"
    )
    assertEquals(hex("a" * 1000000), "34aa973cd4c4daa4f61eeb2bdbad27316534016f")
  }

  test("computes the accept value of RFC 6455") {
    assertEquals(Handshake.accept("dGhlIHNhbXBsZSBub25jZQ=="), "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")
  }
}
