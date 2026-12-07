package com.worxbend.camx.session

/** How the last exchange left the link. `Unauthorized` stops the loop. */
enum Link derives CanEqual:
  case Connecting
  case Online
  case Offline
  case Unauthorized
