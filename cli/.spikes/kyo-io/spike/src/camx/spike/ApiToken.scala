package camx.spike

import kyo.*

/** The camera's bearer token. `toString` is redacted so the value cannot leak through logs or string interpolation. */
final class ApiToken private (val secret: String):
  override def toString: String = "ApiToken(<redacted>)"

object ApiToken:
  private val EnvVariable  = "CAMX_TOKEN"
  private val Declaration  = "API_TOKEN[] ="
  private val QuotedString = "\"([^\"]+)\"".r

  /** A literal token for loopback tests; never the camera's. */
  private[spike] def unsafeFromString(secret: String): ApiToken = ApiToken(secret)

  /** Why no token could be loaded. Messages name the source, never the value. */
  enum LoadError:
    case Unreadable(path: String, cause: String)
    case NotDeclared(path: String)

  /** `$CAMX_TOKEN` when set and non-blank, otherwise the quoted literal after `API_TOKEN[] =` in `credentials`. */
  def load(credentials: Path)(using Frame): ApiToken < (Sync & Abort[LoadError]) =
    System.env[String](EnvVariable).map {
      case Present(fromEnv) if fromEnv.trim.nonEmpty => ApiToken(fromEnv.trim)
      case _                                         => fromHeader(credentials)
    }

  private def fromHeader(credentials: Path)(using Frame): ApiToken < (Sync & Abort[LoadError]) =
    Abort
      .run[FileSystemException](Path.runReadOnly(credentials.read))
      .map {
        case Result.Success(text) => parseDeclaration(text).map(ApiToken(_))
        case Result.Failure(fs)   => Abort.fail(LoadError.Unreadable(credentials.toString, fs.getClass.getSimpleName))
        case Result.Panic(defect) => Abort.panic(defect)
      }
      .map {
        case Present(token) => token
        case Absent         => Abort.fail(LoadError.NotDeclared(credentials.toString))
      }

  /** The literal may sit on the declaration line or the line after it (the firmware header wraps it). */
  private[spike] def parseDeclaration(header: String): Maybe[String] =
    val afterDeclaration = header.indexOf(Declaration) match
      case -1    => ""
      case start => header.substring(start + Declaration.length)
    Maybe.fromOption(QuotedString.findFirstMatchIn(afterDeclaration).map(_.group(1)))
end ApiToken
