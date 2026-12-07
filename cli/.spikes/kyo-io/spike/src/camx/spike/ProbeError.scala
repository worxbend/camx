package camx.spike

/** Why a camera request produced no state. No case carries the token or a request header. */
enum ProbeError derives CanEqual:
  case Transport(kind: String, detail: String)
  case Unauthorized
  case UnexpectedStatus(code: Int)
  case Malformed(detail: String)
