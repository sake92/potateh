package ba.sake.potateh

/** Named status codes from RFC 9110 and RFC 6585. They are plain `Int` constants: a response accepts any code from 100
  * to 599, and codes without a standard reason phrase are sent with an empty one.
  */
object HttpStatus {
  final val Continue = 100
  final val SwitchingProtocols = 101

  final val Ok = 200
  final val Created = 201
  final val Accepted = 202
  final val NonAuthoritativeInformation = 203
  final val NoContent = 204
  final val ResetContent = 205
  final val PartialContent = 206

  final val MultipleChoices = 300
  final val MovedPermanently = 301
  final val Found = 302
  final val SeeOther = 303
  final val NotModified = 304
  final val UseProxy = 305
  final val TemporaryRedirect = 307
  final val PermanentRedirect = 308

  final val BadRequest = 400
  final val Unauthorized = 401
  final val PaymentRequired = 402
  final val Forbidden = 403
  final val NotFound = 404
  final val MethodNotAllowed = 405
  final val NotAcceptable = 406
  final val ProxyAuthenticationRequired = 407
  final val RequestTimeout = 408
  final val Conflict = 409
  final val Gone = 410
  final val LengthRequired = 411
  final val PreconditionFailed = 412
  final val ContentTooLarge = 413
  final val UriTooLong = 414
  final val UnsupportedMediaType = 415
  final val RangeNotSatisfiable = 416
  final val ExpectationFailed = 417
  final val MisdirectedRequest = 421
  final val UnprocessableContent = 422
  final val UpgradeRequired = 426
  final val PreconditionRequired = 428
  final val TooManyRequests = 429
  final val RequestHeaderFieldsTooLarge = 431

  final val InternalServerError = 500
  final val NotImplemented = 501
  final val BadGateway = 502
  final val ServiceUnavailable = 503
  final val GatewayTimeout = 504
  final val HttpVersionNotSupported = 505
  final val NetworkAuthenticationRequired = 511

  /** The standard reason phrase, or empty for a code without one. */
  private[potateh] def reason(code: Int): String = code match {
    case Continue                      => "Continue"
    case SwitchingProtocols            => "Switching Protocols"
    case Ok                            => "OK"
    case Created                       => "Created"
    case Accepted                      => "Accepted"
    case NonAuthoritativeInformation   => "Non-Authoritative Information"
    case NoContent                     => "No Content"
    case ResetContent                  => "Reset Content"
    case PartialContent                => "Partial Content"
    case MultipleChoices               => "Multiple Choices"
    case MovedPermanently              => "Moved Permanently"
    case Found                         => "Found"
    case SeeOther                      => "See Other"
    case NotModified                   => "Not Modified"
    case UseProxy                      => "Use Proxy"
    case TemporaryRedirect             => "Temporary Redirect"
    case PermanentRedirect             => "Permanent Redirect"
    case BadRequest                    => "Bad Request"
    case Unauthorized                  => "Unauthorized"
    case PaymentRequired               => "Payment Required"
    case Forbidden                     => "Forbidden"
    case NotFound                      => "Not Found"
    case MethodNotAllowed              => "Method Not Allowed"
    case NotAcceptable                 => "Not Acceptable"
    case ProxyAuthenticationRequired   => "Proxy Authentication Required"
    case RequestTimeout                => "Request Timeout"
    case Conflict                      => "Conflict"
    case Gone                          => "Gone"
    case LengthRequired                => "Length Required"
    case PreconditionFailed            => "Precondition Failed"
    case ContentTooLarge               => "Content Too Large"
    case UriTooLong                    => "URI Too Long"
    case UnsupportedMediaType          => "Unsupported Media Type"
    case RangeNotSatisfiable           => "Range Not Satisfiable"
    case ExpectationFailed             => "Expectation Failed"
    case MisdirectedRequest            => "Misdirected Request"
    case UnprocessableContent          => "Unprocessable Content"
    case UpgradeRequired               => "Upgrade Required"
    case PreconditionRequired          => "Precondition Required"
    case TooManyRequests               => "Too Many Requests"
    case RequestHeaderFieldsTooLarge   => "Request Header Fields Too Large"
    case InternalServerError           => "Internal Server Error"
    case NotImplemented                => "Not Implemented"
    case BadGateway                    => "Bad Gateway"
    case ServiceUnavailable            => "Service Unavailable"
    case GatewayTimeout                => "Gateway Timeout"
    case HttpVersionNotSupported       => "HTTP Version Not Supported"
    case NetworkAuthenticationRequired => "Network Authentication Required"
    case _                             => ""
  }
}
