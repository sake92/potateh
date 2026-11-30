package ba.sake.potateh

/** Immutable fields in wire order. Repeated fields remain separate. */
final class Headers private (val fields: Vector[(name: String, value: String)]) {
  override def equals(other: Any): Boolean = other match {
    case that: Headers => fields == that.fields
    case _             => false
  }

  override def hashCode(): Int = fields.hashCode()

  override def toString: String = s"Headers($fields)"

  def first(name: String): Option[String] = {
    var index = 0
    while (index < fields.length && !internal.HttpSyntax.equalsIgnoreCaseAscii(fields(index).name, name)) index += 1
    if (index < fields.length) Some(fields(index).value) else None
  }

  def all(name: String): Vector[String] = {
    var matches = Vector.empty[String]
    var index = 0
    while (index < fields.length) {
      val field = fields(index)
      if (internal.HttpSyntax.equalsIgnoreCaseAscii(field.name, name)) matches = matches :+ field.value
      index += 1
    }
    matches
  }

  def add(name: String, value: String): Headers = {
    Headers.validate(name, value)
    new Headers(fields.appended((name = name, value = value)))
  }

  def set(name: String, value: String): Headers = remove(name).add(name, value)

  def remove(name: String): Headers = {
    new Headers(fields.filterNot(field => internal.HttpSyntax.equalsIgnoreCaseAscii(field.name, name)))
  }

}

object Headers {
  val empty: Headers = new Headers(Vector.empty)

  def apply(fields: (name: String, value: String)*): Headers = from(fields.toVector)

  def from(fields: Vector[(name: String, value: String)]): Headers = {
    var index = 0
    while (index < fields.length) {
      val field = fields(index)
      validate(field.name, field.value)
      index += 1
    }
    new Headers(fields)
  }

  /** Fields used as given, without checking names and values here. The server still validates every response field
    * while it serializes the head, so an invalid field cannot reach the wire: the response fails before anything is
    * committed and the client receives a 500. For adapters whose own header model already holds the fields, to skip a
    * second validation pass per response. Prefer `from` elsewhere: it reports an invalid field where it was built.
    */
  def unchecked(fields: Vector[(name: String, value: String)]): Headers = new Headers(fields)

  /** Fields the request or trailer parser already validated through `HttpSyntax.field`. */
  private[potateh] def trusted(fields: Vector[(name: String, value: String)]): Headers = new Headers(fields)

  private def validate(name: String, value: String): Unit = {
    require(internal.HttpSyntax.isTokenName(name), "Invalid header name")
    require(internal.HttpSyntax.isFieldValue(value), "Invalid header value")
  }

}
