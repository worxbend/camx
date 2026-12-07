package com.worxbend.camx.lintspike

object Dirty:
  def bad(limit: Int): Int =
    var count = 0 // scalafix:ok DisableSyntax.var; spike: proves the suppression form
    count += limit
    count
