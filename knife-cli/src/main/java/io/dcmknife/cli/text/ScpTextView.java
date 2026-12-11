package io.dcmknife.cli.text;

import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.scp.ScpSummary;
import java.io.PrintStream;
import java.util.Map;

/** 服务端的文本输出：运行中每个事件一行中文，结束时输出汇总。 */
public final class ScpTextView {
  private ScpTextView() {}

  public static void summary(CommandResult r, PrintStream out) {
    if (r.result() instanceof ScpSummary s) {
      out.println("已停止（原因：" + s.exitReason() + "，" + reason(s.exitReason()) + "）：关联 " + s.associations()
          + " 个，收到文件 " + s.filesStored() + " 个，失败 " + s.failures() + " 个，运行 "
          + s.durationMs() / 1000 + " 秒");
    }
  }

  /** text 模式下把事件逐行打印出来。 */
  public static EventSink eventPrinter(PrintStream out, PrintStream err) {
    return e -> {
      Map<String, Object> d = e.data();
      String line = switch (e.event()) {
        case "scp_started" -> "已启动：AE " + d.get("aet") + "，监听 " + d.get("host") + ":" + d.get("port")
            + (d.containsKey("dir") ? "，收图目录 " + d.get("dir") : "")
            + (d.containsKey("data") ? "，数据文件 " + d.get("data") : "") + "（Ctrl+C 停止）";
        case "mwl_query" -> "查询 来自 " + d.get("callingAet") + "：匹配 " + d.get("matches") + " 条，条件 "
            + d.get("keys");
        case "file_stored" -> "收到 " + d.get("sopInstanceUid") + "  来自 " + d.get("callingAet") + "  患者 "
            + d.get("patientId") + " → " + d.get("path")
            + (Boolean.TRUE.equals(d.get("duplicate")) ? "（重复，已覆盖）" : "");
        case "store_failed" -> "拒收 " + d.get("sopInstanceUid") + "：状态 " + d.get("status") + " "
            + d.get("messageZh");
        case "association" -> association((AssociationReport) d.get("report"));
        case "warning" -> {
          err.println("警告：" + d.get("message") + (d.get("hint") == null ? "" : "（" + d.get("hint") + "）"));
          yield null;
        }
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

  private static String association(AssociationReport r) {
    String who = (r.remote() == null ? "?" : r.remote().aet() + "@" + r.remote().host()) + " → "
        + (r.local() == null ? "?" : r.local().aet());
    return switch (r.outcome()) {
      case ESTABLISHED -> "关联结束：" + who;
      case REJECTED -> "关联被拒：" + who + "，" + (r.error() == null ? "" : r.error().message());
      case ABORTED -> "关联中止：" + who + "，" + (r.error() == null ? "" : r.error().message());
      case FAILED -> "关联失败：" + who + "，" + (r.error() == null ? "" : r.error().message());
    };
  }

  private static String reason(String exitReason) {
    if (exitReason == null) {
      return "未知";
    }
    return switch (exitReason) {
      case "MAX_FILES" -> "达到文件数上限";
      case "MAX_ASSOCIATIONS" -> "达到关联数上限";
      case "IDLE_TIMEOUT" -> "空闲超时";
      case "DURATION" -> "达到运行时长";
      case "INTERRUPTED" -> "被中断";
      default -> exitReason;
    };
  }
}
