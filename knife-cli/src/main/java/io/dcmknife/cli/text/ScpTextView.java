package io.dcmknife.cli.text;

import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.qr.IndexProgress;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.scp.ScpSummary;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;

/** 服务端的文本输出：运行中每个事件一行中文，结束时输出汇总。 */
public final class ScpTextView {
  private ScpTextView() {}

  public static void summary(CommandResult r, PrintStream out) {
    if (r.result() instanceof ScpSummary s) {
      out.println("已停止（原因：" + s.exitReason() + "，" + reason(s.exitReason()) + "）：关联 " + s.associations()
          + " 个，收到文件 " + s.filesStored() + " 个，失败 " + s.failures() + " 个，运行 "
          + s.durationMs() / 1000 + " 秒"
          + (s.commitRequests() == null ? "" : "；存储承诺请求 " + s.commitRequests() + " 个，回报失败 "
              + s.commitReportsFailed() + " 个")
          + (s.mppsCreated() == null ? "" : "；MPPS 创建 " + s.mppsCreated() + " 条，更新 " + s.mppsSet()
              + " 次，拒绝 " + s.mppsRejected() + " 次"));
    }
  }

  public static void hl7Summary(CommandResult r, PrintStream out) {
    if (r.result() instanceof ScpSummary s) {
      out.println("已停止（原因：" + s.exitReason() + "，" + reason(s.exitReason()) + "）：连接 " + s.associations()
          + " 个，收到消息 " + s.filesStored() + " 条，失败 " + s.failures() + " 个，运行 " + s.durationMs() / 1000 + " 秒");
    }
  }

  /** text 模式下把事件逐行打印出来。 */
  public static EventSink eventPrinter(PrintStream out, PrintStream err) {
    return e -> {
      Map<String, Object> d = e.data();
      String line = switch (e.event()) {
        case "scp_started" -> "已启动：AE " + d.get("aet") + "，监听 " + d.get("host") + ":" + d.get("port")
            + (d.containsKey("dir") ? "，收图目录 " + d.get("dir") : "")
            + (d.containsKey("data") ? "，数据文件 " + d.get("data") : "")
            + (d.containsKey("indexed") ? "，已索引 " + d.get("indexed") + " 个实例" : "")
            + (Boolean.TRUE.equals(d.get("commit")) ? "，存储承诺已开启" : "")
            + (Boolean.TRUE.equals(d.get("mpps")) ? "，MPPS 已开启（保存到 " + d.get("mppsDir") + "）" : "")
            + "（Ctrl+C 停止）";
        case "commit_request" -> "存储承诺请求 来自 " + d.get("callingAet") + "：" + d.get("count") + " 个实例，事务 "
            + d.get("transactionUid") + (d.containsKey("diagnosis") ? "，已拒绝（" + d.get("status") + "）："
                + d.get("diagnosis") : "");
        case "commit_report" -> commitReport(d);
        case "mpps_received" -> mpps(d);
        case "index_progress" -> Boolean.TRUE.equals(d.get("done"))
            ? indexLine(d.get("scanned"), d.get("indexed"), d.get("unchanged"), d.get("removed"), d.get("failed"),
                d.get("elapsedMs"))
            : "索引中：已扫描 " + d.get("scanned") + " 个文件，新增 " + d.get("indexed") + " 个";
        case "qr_query" -> "查询 来自 " + d.get("callingAet") + "（" + d.get("model") + " · " + d.get("level")
            + "）：匹配 " + d.get("matches") + " 条，条件 " + d.get("keys");
        case "qr_retrieve" -> d.get("op") + " 来自 " + d.get("callingAet")
            + (d.get("destination") == null ? "" : " → " + d.get("destination")) + "：共 " + d.get("instances")
            + " 个，成功 " + d.get("completed") + "，失败 " + d.get("failed")
            + (Boolean.TRUE.equals(d.get("canceled")) ? "（已取消）" : "");
        case "mwl_query" -> "查询 来自 " + d.get("callingAet") + "：匹配 " + d.get("matches") + " 条，条件 "
            + d.get("keys");
        case "file_stored" -> "收到 " + d.get("sopInstanceUid") + "  来自 " + d.get("callingAet") + "  患者 "
            + d.get("patientId") + " → " + d.get("path")
            + (Boolean.TRUE.equals(d.get("duplicate")) ? "（重复，已覆盖）" : "");
        case "store_failed" -> "拒收 " + d.get("sopInstanceUid") + "：状态 " + d.get("status") + " "
            + d.get("messageZh");
        case "hl7_received" -> hl7(d);
        case "hl7_connection" -> d.get("error") != null
            ? "连接 " + d.get("remote") + " 出错：" + message(d.get("error"))
            : Integer.valueOf(0).equals(d.get("messages")) ? "连接 " + d.get("remote") + " 已断开，没有收到消息" : null;
        case "association" -> Boolean.TRUE.equals(d.get("outbound"))
            ? outbound((AssociationReport) d.get("report"))
            : association((AssociationReport) d.get("report"));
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

  public static String indexLine(IndexProgress p) {
    return indexLine(p.scanned(), p.indexed(), p.unchanged(), p.removed(), p.failed(), p.elapsedMs());
  }

  private static String indexLine(Object scanned, Object indexed, Object unchanged, Object removed, Object failed,
      Object elapsedMs) {
    return "索引完成：扫描 " + scanned + " 个文件，新增 " + indexed + "，未变 " + unchanged + "，删除 " + removed
        + "，无法识别 " + failed + "，用时 " + ((Number) elapsedMs).longValue() / 1000 + " 秒";
  }

  private static String hl7(Map<String, Object> d) {
    return "收到 " + Hl7TextView.plain((String) d.get("type")) + "  控制 ID "
        + Hl7TextView.plain((String) d.get("controlId")) + "  来自 " + d.get("remote") + "，"
        + (Boolean.TRUE.equals(d.get("ackSent")) ? "应答 " + d.get("ackCode") : "未应答")
        + (d.get("path") == null ? "" : " → " + d.get("path"))
        + (d.get("error") == null ? "" : "。" + message(d.get("error")))
        + ("MISMATCH_SUSPECTED".equals(d.get("charsetVerdict")) ? "。编码声明与内容不符"
            : "UNDECLARED_NON_ASCII".equals(d.get("charsetVerdict")) ? "。没有声明编码" : "");
  }

  private static Object message(Object error) {
    return error instanceof Map<?, ?> m ? m.get("message") : error;
  }

  private static String commitReport(Map<String, Object> d) {
    String head = Boolean.TRUE.equals(d.get("ok")) ? "承诺结果已回报" : "承诺结果回报失败";
    String where = "（" + ("new".equals(d.get("mode")) ? "新开关联" : "原关联")
        + (d.get("destination") == null ? "" : " → " + d.get("destination")) + "）";
    StringBuilder sb = new StringBuilder(head + where + "：事务 " + d.get("transactionUid") + "，成功 "
        + d.get("succeeded") + "，失败 " + d.get("failed"));
    if (d.get("diagnosis") != null) {
      sb.append("。").append(d.get("diagnosis"));
    }
    if (d.get("failures") instanceof List<?> failures) {
      for (Object o : failures.subList(0, Math.min(5, failures.size()))) {
        if (o instanceof Map<?, ?> f) {
          sb.append("\n  失败 ").append(f.get("sopInstanceUid")).append("：").append(f.get("reason")).append(" ")
              .append(f.get("reasonText"));
        }
      }
      if (failures.size() > 5) {
        sb.append("\n  ……共 ").append(d.get("failed")).append(" 个失败");
      }
    }
    return sb.toString();
  }

  private static String mpps(Map<String, Object> d) {
    StringBuilder sb = new StringBuilder("MPPS " + ("create".equals(d.get("op")) ? "N-CREATE" : "N-SET")
        + " 来自 " + d.get("callingAet") + "：" + d.get("sopInstanceUid") + "，状态 " + d.get("status") + "，应答 "
        + d.get("responseStatus"));
    if (d.get("messageZh") != null) {
      sb.append("（已拒绝：").append(d.get("messageZh")).append("）");
    }
    if (d.get("worklistMatch") instanceof Map<?, ?> m) {
      sb.append(Boolean.TRUE.equals(m.get("matched")) ? "，已对上工作列表（按 " + m.get("by") + "）"
          : "，工作列表中没有对应预约");
    }
    if (d.get("findings") instanceof List<?> findings) {
      for (Object o : findings) {
        if (o instanceof Map<?, ?> f) {
          sb.append("\n  ").append("error".equals(f.get("level")) ? "错误 " : "提醒 ").append(f.get("code"))
              .append("：").append(f.get("messageZh"));
          for (String key : List.of("patientId", "patientName", "studyInstanceUid")) {
            if (f.get(key) instanceof Map<?, ?> v) {
              sb.append("（MPPS：").append(v.get("mpps")).append("，工作列表：").append(v.get("worklist")).append("）");
            }
          }
        }
      }
    }
    return sb.toString();
  }

  private static String outbound(AssociationReport r) {
    String who = (r.local() == null ? "?" : r.local().aet()) + " → "
        + (r.remote() == null ? "?" : r.remote().aet() + "@" + r.remote().host() + ":" + r.remote().port());
    return switch (r.outcome()) {
      case ESTABLISHED -> "回报关联结束：" + who;
      default -> "回报关联失败：" + who + "，" + (r.error() == null ? "" : r.error().message());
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
