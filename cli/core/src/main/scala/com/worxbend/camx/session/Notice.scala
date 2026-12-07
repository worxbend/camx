package com.worxbend.camx.session

/** A sentence for the UI. `id` increases on every new notice so a repeated sentence still repaints. */
final case class Notice(id: Long, text: String) derives CanEqual
