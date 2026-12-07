package com.worxbend.camx.protocol

/** One exchange. `accepted` is HTTP 200 and `result` `ok`. A refused state is still a `State`. */
enum Reply derives CanEqual:
  case State(status: Int, device: DeviceState)
  case Unauthorized
  case Timeout
  case Failed(reason: String)

  def accepted: Boolean =
    this match
      case State(status, device)              => status == 200 && device.result == ResultCode.Ok
      case Unauthorized | Timeout | Failed(_) => false

object Reply:
  private val StateStatuses = Set(200, 400, 409)

  /** `401` is unauthorized for any body. Anything that is not a state on 200, 400, or 409 is `Failed`, and the body is
    * not copied into the reason.
    */
  def parse(status: Int, body: String): Reply =
    if status == 401 then Unauthorized
    else
      StateJson.parse(body) match
        case Right(device) if StateStatuses.contains(status) => State(status, device)
        case Right(_) | Left(_)                              => Failed(s"Unexpected reply (HTTP $status)")
