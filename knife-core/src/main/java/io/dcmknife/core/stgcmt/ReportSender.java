package io.dcmknife.core.stgcmt;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.AssociationFailure;
import io.dcmknife.core.net.Connected;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.result.KnifeError;
import java.util.function.Consumer;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.DimseRSP;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.pdu.RoleSelection;

/**
 * 新开关联发送承诺结果：提议存储承诺的表示上下文并带角色选择（本机为 SCP），发 N-EVENT-REPORT。关联的诊断报告
 * 保存后交给 {@code onReport}。
 */
public final class ReportSender {
  /** 发送结果；失败时 {@code diagnosis} 为中文原因和建议。 */
  public record SendResult(boolean ok, String destination, String diagnosis) {}

  private final String localAet;
  private final DiagnosisStore store;
  private final Consumer<AssociationReport> onReport;
  private final Timeouts timeouts;

  public ReportSender(String localAet, DiagnosisStore store, Consumer<AssociationReport> onReport) {
    this(localAet, store, onReport, Timeouts.defaults());
  }

  public ReportSender(String localAet, DiagnosisStore store, Consumer<AssociationReport> onReport,
      Timeouts timeouts) {
    this.localAet = localAet;
    this.store = store;
    this.onReport = onReport == null ? r -> {} : onReport;
    this.timeouts = timeouts;
  }

  public SendResult send(Node target, String transactionUid, CommitOutcome outcome) throws InterruptedException {
    return send(target, transactionUid, outcome, StopSignal.NEVER);
  }

  /** 与 {@link #send(Node, String, CommitOutcome)} 相同；{@code stop} 触发时不再等待关联建立。 */
  public SendResult send(Node target, String transactionUid, CommitOutcome outcome, StopSignal stop)
      throws InterruptedException {
    String dest = destination(target);
    var rq = new AAssociateRQ();
    rq.addPresentationContext(new PresentationContext(1, UID.StorageCommitmentPushModel,
        UID.ImplicitVRLittleEndian, UID.ExplicitVRLittleEndian));
    rq.addRoleSelection(new RoleSelection(UID.StorageCommitmentPushModel, false, true));
    try (var connector = new ScuConnector(localAet, timeouts, false, store)) {
      Connected c;
      try {
        c = connector.connect(target, rq, stop);
      } catch (AssociationFailure e) {
        onReport.accept(e.report());
        return new SendResult(false, dest, "新开关联回报到 " + dest + " 失败：" + text(e.error())
            + "；请确认设备接收存储承诺回报的 AE、地址和端口");
      }
      SendResult result;
      try {
        boolean accepted = c.as().getAAssociateAC().getPresentationContexts().stream()
            .anyMatch(PresentationContext::isAccepted);
        if (!accepted) {
          result = new SendResult(false, dest, "设备 " + dest + " 没有接受存储承诺的表示上下文；"
              + "请确认设备开启了存储承诺，并允许接收 N-EVENT-REPORT（角色选择 SCU）");
        } else {
          int eventType = outcome.failed().isEmpty() ? 1 : 2;
          DimseRSP rsp = c.as().neventReport(UID.StorageCommitmentPushModel, CommitService.INSTANCE_UID,
              eventType, CommitService.eventInfo(transactionUid, outcome), null);
          rsp.next();
          int st = rsp.getCommand().getInt(Tag.Status, -1);
          result = st == Status.Success ? new SendResult(true, dest, null)
              : new SendResult(false, dest, "设备对 N-EVENT-REPORT 回了状态 " + CommitService.hex(st)
                  + "，没有接受承诺结果；请检查设备的存储承诺设置");
        }
        c.report().operationDone();
      } catch (java.io.IOException e) {
        c.report().failed(e);
        result = new SendResult(false, dest, "发送承诺结果失败：" + e.getMessage());
      } finally {
        onReport.accept(c.finish());
      }
      return result;
    }
  }

  static String destination(Node n) {
    return n.aet() + "@" + n.host() + ":" + n.port();
  }

  private static String text(KnifeError e) {
    return e.message() + (e.hint() == null ? "" : "（" + e.hint() + "）");
  }
}
