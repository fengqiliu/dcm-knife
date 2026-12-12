package io.dcmknife.core.scp;

import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.qr.QrIndex;
import java.io.IOException;
import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.PDVInputStream;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCStoreSCP;
import org.dcm4che3.net.service.DicomServiceException;

/**
 * 模拟 PACS 收图的 Storage SCP。收到的影像按患者/检查/序列分目录存放；每个关联生成诊断报告并发出
 * {@code association} 事件；可以固定返回某个失败状态，用来模拟对方出错。给定索引时，收到的文件立即写入 QR 索引。
 */
public final class StorageScp extends ScpBase {

  private final StorageScpOptions opts;
  private final InstanceReceiver receiver;
  private final QrIndex index;

  public StorageScp(StorageScpOptions opts, EventSink events, DiagnosisStore store) {
    this(opts, events, store, null);
  }

  /** @param index 收图后同步写入的 QR 索引，null 表示不写 */
  public StorageScp(StorageScpOptions opts, EventSink events, DiagnosisStore store, QrIndex index) {
    super("dcmknife-storescp", opts.aet(), opts.bindHost(), opts.port(), opts.acceptCallingAets(), events, store);
    this.opts = opts;
    this.index = index;
    this.receiver = new InstanceReceiver(new ReceivedFileWriter(opts.dir()), events);
    String[] tss = opts.transferSyntaxes().isEmpty() ? new String[] {"*"}
        : opts.transferSyntaxes().toArray(String[]::new);
    if (opts.sopClasses().isEmpty()) {
      ae.addTransferCapability(new TransferCapability(null, "*", TransferCapability.Role.SCP, tss));
    } else {
      for (String cuid : opts.sopClasses()) {
        ae.addTransferCapability(new TransferCapability(null, cuid, TransferCapability.Role.SCP, tss));
      }
    }
    registry.addDicomService(new StoreService());
  }

  @Override
  protected Map<String, Object> startedData() {
    return data("dir", opts.dir().toString());
  }

  private final class StoreService extends BasicCStoreSCP {
    StoreService() {
      super("*");
    }

    @Override
    protected void store(Association as, PresentationContext pc, Attributes rq, PDVInputStream data,
        Attributes rsp) throws IOException {
      if (opts.respondStatus() != null) {
        data.skipAll();
        rsp.setInt(Tag.Status, VR.US, opts.respondStatus());
        countFailure();
        receiver.storeFailed(rq.getString(Tag.AffectedSOPInstanceUID), StatusExplainer.explain(opts.respondStatus()));
        return;
      }
      try {
        var written = receiver.receive(as, pc, rq, data);
        countFileStored();
        if (index != null) {
          index.put(opts.dir(), written.path());
        }
      } catch (DicomServiceException e) {
        countFailure();
        throw e;
      }
    }
  }
}
