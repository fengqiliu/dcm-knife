package io.dcmknife.cli.text;

import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.scu.ItemResult;
import io.dcmknife.core.scu.StoreResult;
import java.io.PrintStream;

/** store 的文本输出：运行中输出失败的文件和进度，结束时输出汇总。 */
public final class StoreTextView {
  private StoreTextView() {}

  public static EventSink eventPrinter(PrintStream out) {
    return e -> {
      String line = switch (e.event()) {
        case "file_result" -> {
          Object result = e.data().get("result");
          yield ItemResult.SUCCESS.equals(result) || ItemResult.NOT_SENT.equals(result) ? null
              : "[" + result + "] " + e.data().get("path")
                  + (e.data().get("message") == null ? "" : "：" + e.data().get("message"));
        }
        case "progress" -> "进度：" + e.data().get("done") + "/" + e.data().get("total") + "，失败 "
            + e.data().get("failed");
        default -> null;
      };
      if (line != null) {
        synchronized (out) {
          out.println(line);
          out.flush();
        }
      }
    };
  }

  public static void summary(CommandResult r, PrintStream out) {
    if (!(r.result() instanceof StoreResult s)) {
      return;
    }
    out.println("任务 " + s.jobId() + " → " + s.node().aet() + "@" + s.node().host() + ":" + s.node().port());
    out.println("共 " + s.total() + " 个：成功 " + s.succeeded() + "，警告 " + s.warnings() + "，失败 " + s.failed()
        + "，未发送 " + s.notSent() + "，跳过 " + s.skipped() + "，用时 " + s.durationMs() + " 毫秒");
    if (s.failed() + s.notSent() > 0) {
      out.println("续传：dcmknife store " + (s.node().name() == null ? s.node().aet() + "@" + s.node().host()
          + ":" + s.node().port() : s.node().name()) + " --resume " + s.jobId());
    }
  }
}
