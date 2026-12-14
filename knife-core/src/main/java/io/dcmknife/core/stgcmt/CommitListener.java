package io.dcmknife.core.stgcmt;

import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.scp.ScpBase;
import java.util.Map;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.service.DicomService;

/**
 * 存储承诺客户端等待回报期间的监听端：以本机 AE 接受 PACS 另开的关联，收 N-EVENT-REPORT。PACS 带角色选择请求
 * SCP 角色或不带角色选择都接受；另提供 C-ECHO，便于 PACS 测通。新关联的诊断报告写入诊断日志。
 */
final class CommitListener extends ScpBase {
  CommitListener(String aet, int port, DicomService receiver, DiagnosisStore store) {
    super("dcmknife-commit-listener", aet, "0.0.0.0", port, null, EventSink.NOOP, store);
    ae.addTransferCapability(new TransferCapability(null, UID.StorageCommitmentPushModel,
        TransferCapability.Role.SCU, "*"));
    ae.addTransferCapability(new TransferCapability(null, UID.StorageCommitmentPushModel,
        TransferCapability.Role.SCP, "*"));
    registry.addDicomService(receiver);
  }

  @Override
  protected Map<String, Object> startedData() {
    return Map.of("purpose", "commit_report");
  }
}
