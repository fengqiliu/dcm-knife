package io.dcmknife.core.diag;

import java.util.function.Consumer;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.AssociationMonitor;
import org.dcm4che3.net.pdu.AAssociateRJ;

/**
 * 给 SCP 用的关联监视器：对方发起的关联被接受、拒绝或失败时生成诊断报告。被接受的关联在关闭时收尾，然后回调
 * {@code sink}。
 */
public final class InboundReportMonitor implements AssociationMonitor {
  private final Consumer<AssociationReport> sink;

  public InboundReportMonitor(Consumer<AssociationReport> sink) {
    this.sink = sink;
  }

  @Override
  public void onAssociationEstablished(Association as) {
    // 本机主动发起的关联，由 SCU 一侧自己生成报告
  }

  @Override
  public void onAssociationAccepted(Association as) {
    ReportBuilder b = ReportBuilder.inbound(as);
    as.addAssociationListener(closed -> {
      b.operationDone();
      b.released();
      Throwable ex = closed.getException();
      if (ex != null) {
        b.failed(ex);
      }
      sink.accept(b.build());
    });
  }

  @Override
  public void onAssociationRejected(Association as, AAssociateRJ rj) {
    sink.accept(ReportBuilder.inbound(as).failed(rj).build());
  }

  @Override
  public void onAssociationFailed(Association as, Throwable e) {
    sink.accept(ReportBuilder.inbound(as).failed(e).build());
  }
}
