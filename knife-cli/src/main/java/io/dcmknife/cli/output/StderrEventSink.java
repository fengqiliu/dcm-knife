package io.dcmknife.cli.output;

import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import java.io.PrintStream;

/** text/json 模式下把事件简要写到 stderr，绝不写 stdout。 */
public final class StderrEventSink implements EventSink {
  private final PrintStream err;

  public StderrEventSink(PrintStream err) {
    this.err = err;
  }

  @Override
  public void emit(KnifeEvent e) {
    StringBuilder sb = new StringBuilder("[").append(e.event()).append(']');
    e.data().forEach((k, v) -> sb.append(' ').append(k).append('=').append(v));
    synchronized (err) {
      err.println(sb);
      err.flush();
    }
  }
}
