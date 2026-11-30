package ba.sake.potateh.internal

import scala.util.boundary

import boundary.break

private[potateh] object HttpSyntax {

  private val MaxEmptyListElements = 8
  private val EmptyListElements = Some(Vector.empty[String])

  def listElements(values: Vector[String]): Option[Vector[String]] = boundary {
    if (values.isEmpty) break(EmptyListElements)
    val elements = Vector.newBuilder[String]
    var empty = 0
    val iterator = values.iterator
    while (iterator.hasNext) {
      val value = iterator.next()
      var start = 0
      var end = value.indexOf(',')
      while (end >= 0) {
        val element = trimOws(value.substring(start, end))
        if (element.isEmpty) empty += 1 else elements += element
        if (empty > MaxEmptyListElements) break(None)
        start = end + 1
        end = value.indexOf(',', start)
      }
      val element = trimOws(value.substring(start))
      if (element.isEmpty) empty += 1 else elements += element
      if (empty > MaxEmptyListElements) break(None)
    }
    Some(elements.result())
  }

  /** Parses a field line: `valid` gets its name and trimmed value, and an invalid line yields `invalid`. Both are
    * inlined, so the caller chooses the result type and nothing is allocated beyond what `valid` builds.
    */
  inline def field[T](line: String)(inline valid: (String, String) => T)(inline invalid: => T): T = {
    val colon = line.indexOf(':')
    if (colon <= 0 || !allHave(line, 0, colon, TokenClass) || !allHave(line, colon + 1, line.length, FieldValueClass)) {
      invalid
    } else {
      var start = colon + 1
      var end = line.length
      while (start < end && isOws(line.charAt(start))) start += 1
      while (end > start && isOws(line.charAt(end - 1))) end -= 1
      valid(line.substring(0, colon), line.substring(start, end))
    }
  }

  inline def isOws(c: Char): Boolean = c == ' ' || c == '\t'

  private def isFieldValueChar(c: Char): Boolean = c == '\t' || (c >= ' ' && c != 127 && c <= 255)

  /** Character classes of Latin-1, as bits: [[TokenClass]] and [[FieldValueClass]]. Lets a loop check every character
    * of a field with one load and AND, and branch once at the end.
    */
  private val classes: Array[Byte] = Array.tabulate[Byte](256) { code =>
    val c = code.toChar
    ((if (isToken(c)) TokenClass else 0) | (if (isFieldValueChar(c)) FieldValueClass else 0)).toByte
  }

  final val TokenClass = 1
  final val FieldValueClass = 2

  /** The classes of `c`; none for characters above Latin-1. */
  inline def charClasses(c: Char): Int = if (c <= 255) classes(c) else 0

  def trimOws(value: String): String = {
    var start = 0
    var end = value.length
    while (start < end && isOws(value.charAt(start))) start += 1
    while (end > start && isOws(value.charAt(end - 1))) end -= 1
    value.substring(start, end)
  }

  /** The index of the first non-OWS character of `line` at or after `start`. */
  def skipOws(line: String, start: Int): Int = {
    var index = start
    while (index < line.length && isOws(line.charAt(index))) index += 1
    index
  }

  def isToken(c: Char): Boolean = {
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
    (c match {
      case '!' | '#' | '$' | '%' | '&' | '\'' | '*' | '+' | '-' | '.' | '^' | '_' | '`' | '|' | '~' => true
      case _                                                                                        => false
    })
  }

  def isTokenName(value: String): Boolean = value.nonEmpty && allHave(value, 0, value.length, TokenClass)

  def areTokens(values: Seq[String]): Boolean = {
    var index = 0
    while index < values.length && isTokenName(values(index)) do index += 1
    index == values.length
  }

  def isFieldValue(value: String): Boolean = allHave(value, 0, value.length, FieldValueClass)

  /** Whether every character in `[from, until)` has `characterClass`. Accumulates and branches once at the end. */
  private def allHave(value: String, from: Int, until: Int, characterClass: Int): Boolean = {
    var valid = characterClass
    var index = from
    while (index < until) {
      valid &= charClasses(value.charAt(index))
      index += 1
    }
    valid != 0
  }

  def equalsIgnoreCaseAscii(left: String, right: String): Boolean = {
    if (left eq right) true
    else if (left.length != right.length) false
    else {
      var index = 0
      var equal = true
      while (index < left.length && equal) {
        equal = asciiLower(left.charAt(index)) == asciiLower(right.charAt(index))
        index += 1
      }
      equal
    }
  }

  private inline def asciiLower(value: Char): Char = {
    if (value >= 'A' && value <= 'Z') (value + ('a' - 'A')).toChar else value
  }

}
