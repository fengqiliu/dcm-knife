package io.dcmknife.cli.output;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dcmknife.cli.text.TextView;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeWarning;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * 按格式输出结果。
 *
 * <ul>
 *   <li>json/jsonl：stdout 固定包装成 UTF-8，与系统默认编码无关；stdout 只写 JSON。
 *   <li>jsonl：事件逐行输出，最后一行是带 {@code "event":"result"} 的外层结果。
 *   <li>text：直接使用传入的流，保持控制台原有编码；错误和警告写 stderr。
 * </ul>
 */
public final class OutputWriter {
  private final Format format;
  private final PrintStream out;
  private final PrintStream err;

  public OutputWriter(Format format, PrintStream rawOut, PrintStream err) {
    this.format = format;
    this.out = format.isJson() ? new PrintStream(rawOut, true, StandardCharsets.UTF_8) : rawOut;
    this.err = err;
  }

  public Format format() {
    return format;
  }

  /** 实际写结果的 stdout（json 模式下已是 UTF-8）。 */
  public PrintStream out() {
    return out;
  }

  /** 当前格式下使用的事件接收方。 */
  public EventSink eventSink(boolean verbose) {
    if (format == Format.JSONL) {
      return new JsonlEventSink(out);
    }
    return verbose ? new StderrEventSink(err) : EventSink.NOOP;
  }

  public void write(CommandResult r, TextView view) {
    for (KnifeWarning w : r.warnings()) {
      err.println("警告：" + w.message() + (w.hint() == null ? "" : "（" + w.hint() + "）"));
    }
    switch (format) {
      case JSON -> writeJson(Json.MAPPER.valueToTree(r));
      case JSONL -> {
        ObjectNode line = Json.MAPPER.createObjectNode();
        line.put("event", "result");
        line.setAll((ObjectNode) Json.MAPPER.valueToTree(r));
        writeJson(line);
      }
      case TEXT -> writeText(r, view);
    }
  }

  private void writeJson(Object node) {
    try {
      String s = Json.MAPPER.writeValueAsString(node);
      synchronized (out) {
        out.println(s);
        out.flush();
      }
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  private void writeText(CommandResult r, TextView view) {
    if (view != null && r.result() != null) {
      view.render(r, out);
    }
    KnifeError e = r.error();
    if (e != null) {
      err.println("错误 [" + e.code() + "]：" + e.message());
      if (e.hint() != null) {
        err.println("提示：" + e.hint());
      }
    }
    out.flush();
    err.flush();
  }
}
