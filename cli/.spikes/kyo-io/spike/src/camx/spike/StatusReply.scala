package camx.spike

import kyo.*

/** Maps a raw HTTP reply to camera state the way the firmware defines its codes: 200, 400 and 409 carry a state body;
  * 401 and 404 carry `{"error":...}`.
  */
object StatusReply:
  private val StateBearing = Set(200, 400, 409)
  private val Unauthorized = 401

  def interpret(code: Int, body: String)(using Frame): CameraState < Abort[ProbeError] =
    if code == Unauthorized then Abort.fail(ProbeError.Unauthorized)
    else if !StateBearing.contains(code) then Abort.fail(ProbeError.UnexpectedStatus(code))
    else
      Json.decode[CameraState](body) match
        case Result.Success(state) => state
        case Result.Failure(error) => Abort.fail(ProbeError.Malformed(error.getMessage))
        case Result.Panic(defect)  => Abort.panic(defect)
