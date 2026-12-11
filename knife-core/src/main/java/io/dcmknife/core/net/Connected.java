package io.dcmknife.core.net;

import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.diag.PduLogCapture;
import io.dcmknife.core.diag.ReportBuilder;
import org.dcm4che3.net.Association;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 已建立的关联。关闭时先释放关联，再收尾并保存诊断报告；无论成功还是失败都会保存。 */
public final class Connected implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(Connected.class);

  private final Association as;
  private final ReportBuilder report;
  private final PduLogCapture capture;
  private final DiagnosisStore store;
  private AssociationReport finished;

  Connected(Association as, ReportBuilder report, PduLogCapture capture, DiagnosisStore store) {
    this.as = as;
    this.report = report;
    this.capture = capture;
    this.store = store;
  }

  public Association as() {
    return as;
  }

  public ReportBuilder report() {
    return report;
  }

  /** 释放关联（如果还在）并返回已收尾、已保存的报告；可以重复调用。 */
  public synchronized AssociationReport finish() {
    if (finished != null) {
      return finished;
    }
    if (as.isReadyForDataTransfer()) {
      try {
        as.release();
        as.waitForSocketClose();
        report.released();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        as.abort();
      } catch (Exception e) {
        LOG.debug("释放关联失败", e);
        if (report.error() == null) {
          report.failed(e);
        }
        as.abort();
      }
    }
    finished = ScuConnector.finishReport(report, capture, store);
    return finished;
  }

  @Override
  public void close() {
    finish();
  }
}
