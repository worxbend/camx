package com.worxbend.camx;

import io.worxbend.tui.dsl.TuiApp;

/** `TuiApp.quit` is Scala-protected and `CamxTui` is final. The method is public on the JVM, so the signal handler
  * calls it from here. No reflection.
  */
public final class TuiControl {
  private TuiControl() {}

  public static void quit(TuiApp app) {
    app.quit();
  }
}
