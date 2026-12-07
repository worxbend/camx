package com.worxbend.camx.spike.glyphora

import io.worxbend.tui.dsl.* // documented exception: tui-dsl is designed as one-import vocabulary

/** Compile-checks the widget vocabulary a camera dashboard needs: top bar, gauges, a key/value table, a sparkline, a
  * badge, a notice and status-bar key hints. Static data; the cheat sheet's widget snippets are copied from here.
  */
final class TelemetryPreviewApp(snapshot: TelemetryPreviewApp.Snapshot) extends TuiApp:

  override def bindings: KeyBindings = KeyBindings(
    binding("left", "pan -")(()),
    binding("right", "pan +")(()),
    binding("space", "stop")(()),
    binding("q", "quit")(quit()),
  )

  def view(using ReactiveScope, Theme): Element =
    scaffold(
      topBar = Some(topBar("camx", right = snapshot.host)),
      statusBar = Some(statusBar(bindings)),
    ) {
      row(axes.fill(2), details.fill(1)).gap(1)
    }

  private def axes(using Theme): Element =
    panel("Axes")(
      row(text("Pan").length(5), gauge(snapshot.panRatio).label(f"${snapshot.panDegrees}%.1f°").fill).length(1),
      row(text("Tilt").length(5), gauge(snapshot.tiltRatio).label(f"${snapshot.tiltDegrees}%.1f°").fill).length(1),
      sparkline(snapshot.rssiHistory).length(1),
      notice("motors armed", NoticeLevel.Warning).length(1),
    ).rounded

  private def details(using Theme): Element =
    panel("State")(
      row(badge(NoticeLevel.Success), text(" online")).length(1),
      table(snapshot.fields.map((name, value) => Seq(name, value)), Constraint.Length(8), Constraint.Fill(1))
        .header("field", "value")
        .fill,
    ).rounded

object TelemetryPreviewApp:

  final case class Snapshot(
      host: String,
      panDegrees: Double,
      tiltDegrees: Double,
      rssiHistory: Seq[Long],
      fields: Seq[(String, String)],
  ):
    def panRatio: Double  = (panDegrees + PanSpanDegrees / 2) / PanSpanDegrees
    def tiltRatio: Double = (tiltDegrees + TiltSpanDegrees / 2) / TiltSpanDegrees

  private val PanSpanDegrees: Double  = 360.0
  private val TiltSpanDegrees: Double = 180.0
