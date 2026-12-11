package io.dcmknife.core.scu;

import io.dcmknife.core.diag.AssociationReport;
import java.util.List;

/**
 * 批量发送的结果。total 包含跳过的文件。
 *
 * @param failures 失败、未发送和跳过的文件明细，最多 {@value #MAX_FAILURES} 条
 * @param associations 每个关联的诊断报告
 */
public record StoreResult(
    String jobId, NodeSummary node, int total, int succeeded, int warnings, int failed, int notSent,
    int skipped, List<ItemResult> failures, List<AssociationReport> associations, long durationMs) {
  public static final int MAX_FAILURES = 100;
}
