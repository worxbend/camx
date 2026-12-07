package com.worxbend.camx.session

import com.worxbend.camx.protocol.DeviceState

/** The snapshot the TUI and the one-shot commands read. `jogActive` is the local jog, not the camera flag. */
final case class SessionState(
    link: Link,
    device: Option[DeviceState],
    owned: Boolean,
    jogActive: Boolean,
    pendingOp: Option[String],
    notice: Option[Notice],
) derives CanEqual
