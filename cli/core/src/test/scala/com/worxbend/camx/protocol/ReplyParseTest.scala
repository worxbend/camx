package com.worxbend.camx.protocol

import munit.FunSuite

final class ReplyParseTest extends FunSuite:
  private val state =
    """{"epoch":9,"seq":1,"result":"ok","armed":false,"referenced":true,"stopped":false,"moving":false,"axes":[{"degrees":1,"minimum":-1,"maximum":1},{"degrees":2,"minimum":-2,"maximum":2}]}"""

  test(
    "400 with a state is a refused State; bad_request and 404 are Failed; 401 is Unauthorized; 200 with a non-ok result is not accepted"
  ):
    val refused = Reply.parse(400, state.replace("\"ok\"", "\"range\""))
    refused match
      case Reply.State(status, device) =>
        assertEquals(status, 400)
        assertEquals(device.result, ResultCode.Range)
        assertEquals(refused.accepted, false)
      case other                       =>
        fail(other.toString)

    assertEquals(Reply.parse(400, """{"error":"bad_request"}"""), Reply.Failed("Unexpected reply (HTTP 400)"))
    assertEquals(Reply.parse(404, """{"error":"not_found"}"""), Reply.Failed("Unexpected reply (HTTP 404)"))
    assertEquals(Reply.parse(401, """{"error":"unauthorized"}"""), Reply.Unauthorized)
    assertEquals(Reply.parse(401, state), Reply.Unauthorized)
    assert(!Reply.parse(401, "not-json").toString.contains("not-json"))

    val busy = Reply.parse(200, state.replace("\"ok\"", "\"busy\""))
    busy match
      case Reply.State(status, device) =>
        assertEquals(status, 200)
        assertEquals(device.result, ResultCode.Busy)
        assertEquals(busy.accepted, false)
      case other                       =>
        fail(other.toString)

    assertEquals(Reply.parse(200, state).accepted, true)
    assertEquals(Reply.parse(500, state), Reply.Failed("Unexpected reply (HTTP 500)"))

  test("a Failed reason does not include the body"):
    val reply = Reply.parse(404, """{"error":"not_found","token":"should-not-appear"}""")
    assertEquals(reply, Reply.Failed("Unexpected reply (HTTP 404)"))
