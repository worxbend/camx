package com.worxbend.camx.cli

/** Help text and the stderr sentences for a bad argv. Help prints [[Synopsis]] on stdout. A usage error prints one
  * sentence plus the synopsis.
  */
object Usage:
  val Synopsis: String =
    """camx discover [--wait SECONDS]
      |camx tui [--host A.B.C.D] [--port N]
      |camx state|config|arm|disarm|stop|center [--host A.B.C.D] [--port N]
      |camx ref [PAN TILT]
      |camx move PAN TILT [SPEED] [--retarget]
      |camx rel PAN TILT [--speed S] [--retarget]
      |camx center [--speed S] [--retarget]
      |camx jog PAN TILT SECONDS
      |camx save N
      |camx go N [--speed S] [--retarget]
      |camx set KEY=VALUE ...
      |camx motion KEY=VALUE ...
      |camx help""".stripMargin

  def rejected(detail: String): String =
    s"camx: $detail\n$Synopsis"

  def badAddress(text: String): String =
    s"$BadAddressPrefix $text\n$Synopsis"

  def isBadAddress(message: String): Boolean =
    message.startsWith(BadAddressPrefix)

  private val BadAddressPrefix: String = "camx: bad address:"
