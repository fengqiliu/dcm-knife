package io.dcmknife.cli.text;

import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.AssociationReport.Endpoint;
import io.dcmknife.core.diag.AssociationReport.PcRow;
import io.dcmknife.core.diag.AssociationReport.Timings;
import io.dcmknife.core.result.KnifeError;
import java.io.PrintStream;

/** 把关联诊断报告渲染成中文文本：双方信息、PC 对照表、原因和建议、各阶段耗时。 */
public final class DiagnosisTextView {
  private DiagnosisTextView() {}

  public static void render(AssociationReport r, PrintStream out) {
    out.println("── 关联诊断 ──");
    out.println("本机：" + endpoint(r.local()) + "    对方：" + endpoint(r.remote()));
    out.println("方向：" + (r.direction() == AssociationReport.Direction.OUTBOUND ? "本机发起" : "对方发起")
        + "    结果：" + outcome(r.outcome()));
    if (r.acceptedMaxPdu() != null || r.remoteImplClassUid() != null) {
      out.println("对方实现：" + nullToDash(r.remoteImplClassUid()) + " " + nullToDash(r.remoteImplVersionName())
          + "    最大 PDU：提议 " + nullToDash(r.proposedMaxPdu()) + " / 对方 " + nullToDash(r.acceptedMaxPdu()));
    }
    if (r.tls() != null) {
      var t = r.tls();
      out.println("TLS：" + (t.protocol() == null ? "握手未完成" : t.protocol() + "  " + t.cipherSuite())
          + (t.insecure() ? "    已跳过证书校验" : ""));
      if (t.peerSubject() != null) {
        out.println("对方证书：" + t.peerSubject() + "    签发者：" + t.peerIssuer() + "    有效期至 "
            + t.peerNotAfter());
      }
    }
    if (!r.presentationContexts().isEmpty()) {
      out.println("表示上下文：");
      for (PcRow pc : r.presentationContexts()) {
        String mark = "ACCEPTED".equals(pc.result()) ? "  √ " : "  × ";
        out.println(mark + "PC " + pc.pcid() + "  " + pc.abstractSyntaxName() + "  " + pc.explanationZh());
      }
    }
    KnifeError e = r.error();
    if (e != null) {
      out.println("原因：[" + e.code() + "] " + e.message());
      if (e.hint() != null) {
        out.println("建议：" + e.hint());
      }
      if (("ASSOC_ABORTED".equals(e.code()) || "PEER_CLOSED".equals(e.code())) && r.remote() != null
          && r.remote().port() != null) {
        out.println("如需原始字节，请用 Wireshark 抓包，过滤器 tcp.port==" + r.remote().port()
            + "，协议选 DICOM");
      }
    }
    out.println("耗时：" + timings(r.timings()));
  }

  private static String timings(Timings t) {
    var sb = new StringBuilder();
    append(sb, "连接", t.connectMs());
    append(sb, "协商", t.negotiateMs());
    append(sb, "操作", t.operationMs());
    append(sb, "释放", t.releaseMs());
    sb.append("合计 ").append(t.totalMs()).append(" 毫秒");
    return sb.toString();
  }

  private static void append(StringBuilder sb, String name, Long ms) {
    if (ms != null) {
      sb.append(name).append(' ').append(ms).append(" 毫秒，");
    }
  }

  private static String outcome(AssociationReport.Outcome o) {
    return switch (o) {
      case ESTABLISHED -> "已建立";
      case REJECTED -> "被拒绝";
      case ABORTED -> "被中止";
      case FAILED -> "失败";
    };
  }

  private static String endpoint(Endpoint e) {
    if (e == null) {
      return "-";
    }
    String addr = e.host() == null ? "" : "@" + e.host() + (e.port() == null ? "" : ":" + e.port());
    return nullToDash(e.aet()) + addr;
  }

  private static String nullToDash(Object o) {
    return o == null ? "-" : o.toString();
  }
}
