package io.dcmknife.core.net;

import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.result.KnifeError;

/** 关联没有建立起来（连接失败、被拒、没有可用的表示上下文等），附带已经保存的诊断报告。 */
public class AssociationFailure extends Exception {
  private final transient AssociationReport report;
  private final KnifeError error;

  public AssociationFailure(AssociationReport report, KnifeError error, Throwable cause) {
    super(error.code() + ": " + error.message(), cause);
    this.report = report;
    this.error = error;
  }

  public AssociationReport report() {
    return report;
  }

  public KnifeError error() {
    return error;
  }
}
