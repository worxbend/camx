package com.worxbend.camx.tui

import com.worxbend.camx.protocol.Axis
import com.worxbend.camx.protocol.FaultCode
import com.worxbend.camx.session.Link
import com.worxbend.camx.session.Notice
import com.worxbend.camx.session.SessionState

import io.worxbend.tui.dsl.*

/** One frame of the pilot. Modes carry a colour and a word. `NoticeLevel` has no `CanEqual`, so this type does not
  * derive one.
  */
final case class Dashboard(
    host: String,
    modes: Vector[Dashboard.ModeWord],
    panRatio: Double,
    panDegrees: String,
    tiltRatio: Double,
    tiltDegrees: String,
    speed: String,
    presets: String,
    sentenceId: Long,
    sentence: String,
    autoStop: String,
    helpOpen: Boolean,
)

object Dashboard:
  final case class ModeWord(word: String, level: NoticeLevel)

  final case class Source(
      host: String,
      state: SessionState,
      rejection: Option[Notice],
      releases: Keys.ReleaseReports,
      helpOpen: Boolean,
  )

  private val HelpWidth  = 72
  private val HelpHeight = 22
  private val HelpTitle  = "camx keys"

  def from(source: Source): Dashboard =
    val pan  = readout(source.state, _.pan)
    val tilt = readout(source.state, _.tilt)
    val line = sentence(source.state, source.rejection)
    Dashboard(
      host = source.host,
      modes = modeWords(source.state),
      panRatio = pan.ratio,
      panDegrees = pan.degrees,
      tiltRatio = tilt.ratio,
      tiltDegrees = tilt.degrees,
      speed = speedLine(source.state),
      presets = presetLine(source.state),
      sentenceId = line._1,
      sentence = line._2,
      autoStop = if source.releases == Keys.ReleaseReports.Absent then Keys.AutoStop else "",
      helpOpen = source.helpOpen,
    )

  def frame(
      model: Dashboard,
      bindings: KeyBindings,
      onPress: KeyEvent => Boolean,
      onRelease: KeyEvent => Boolean,
  )(using Theme): Element =
    val shell = scaffold(
      topBar = Some(topBar("camx", right = model.host)),
      statusBar = Some(statusBar(bindings)),
    )(body(model, onPress, onRelease))
    if model.helpOpen then layers(shell, centered(HelpWidth, HelpHeight)(helpOverlay(bindings, HelpTitle)))
    else shell

  private def body(
      model: Dashboard,
      onPress: KeyEvent => Boolean,
      onRelease: KeyEvent => Boolean,
  )(using Theme): Element =
    column(
      modeLine(model.modes),
      axisLine("Pan", model.panRatio, model.panDegrees),
      axisLine("Tilt", model.tiltRatio, model.tiltDegrees),
      text(model.speed).length(1),
      text(model.presets).length(1),
      sentenceLine(model),
      text(model.autoStop).length(1),
      jogPanel(onPress, onRelease),
    ).fill

  private def modeLine(modes: Vector[ModeWord])(using Theme): Element =
    row(modes.map(mode => row(badge(mode.level), text(s" ${mode.word}"))).toSeq*).length(1)

  private def axisLine(label: String, ratio: Double, degrees: String)(using Theme): Element =
    row(text(label).length(6), gauge(ratio).label(degrees).fill).length(1)

  private def sentenceLine(model: Dashboard)(using Theme): Element =
    if model.sentence.isEmpty then text("").length(1)
    else notice(model.sentence, NoticeLevel.Warning).key(model.sentenceId.toString).length(1)

  private def jogPanel(onPress: KeyEvent => Boolean, onRelease: KeyEvent => Boolean)(using Theme): Element =
    panel(Keys.HoldToJog)(text("arrows")).rounded.autofocus
      .key("jog")
      .onKeyEvent(onPress)
      .onKeyRelease(onRelease)
      .fill

  private def modeWords(state: SessionState): Vector[ModeWord] =
    val device  = state.device
    val offline = state.link != Link.Online || device.isEmpty
    val flagged = Vector(
      Option.when(offline)(ModeWord("offline", NoticeLevel.Warning)),
      Option.when(device.exists(_.isArmed))(ModeWord("armed", NoticeLevel.Success)),
      Option.when(device.exists(_.isStopped))(ModeWord("stopped", NoticeLevel.Error)),
      Option.when(device.exists(_.fault != FaultCode.Ok))(ModeWord("fault", NoticeLevel.Error)),
    ).flatten
    if flagged.isEmpty then Vector(ModeWord("online", NoticeLevel.Success)) else flagged

  private def readout(state: SessionState, axis: com.worxbend.camx.protocol.Axes => Axis): Readout =
    state.device match
      case Some(device) =>
        val present = axis(device.axes)
        Readout(ratio(present), f"${present.degrees}%.1f°")
      case None         => Readout(0.0, "—")

  private def ratio(axis: Axis): Double =
    val span = axis.maximum - axis.minimum
    if span == 0.0 || !span.isFinite || !axis.degrees.isFinite then 0.0
    else clamp((axis.degrees - axis.minimum) / span)

  private def clamp(raw: Double): Double =
    math.max(0.0, math.min(1.0, raw))

  private def speedLine(state: SessionState): String =
    state.device match
      case Some(device) => f"speed ${device.motion.speed}%.2f"
      case None         => "speed —"

  private def presetLine(state: SessionState): String =
    state.device match
      case Some(_) => "presets 0 1 2 3 4 5 6 7"
      case None    => "presets —"

  private def sentence(state: SessionState, rejection: Option[Notice]): (Long, String) =
    rejection.orElse(state.notice) match
      case Some(notice) => (notice.id, notice.text)
      case None         => (0L, "")

  private final case class Readout(ratio: Double, degrees: String)
