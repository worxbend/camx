package camx.spike

/** One named self-test assertion and what was actually observed. */
final case class SelfCheck(name: String, passed: Boolean, observed: String):
  def line: String = s"${if passed then "PASS" else "FAIL"}  $name  ($observed)"
