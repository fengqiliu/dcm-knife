package io.dcmknife.core.scp;

import io.dcmknife.core.diag.DiagnosisStore;
import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import java.io.IOException;
import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.PDVInputStream;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCStoreSCP;
import org.dcm4che3.net.service.DicomServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 模拟 PACS 收图的 Storage SCP。收到的影像按患者/检查/序列分目录存放；每个关联生成诊断报告并发出
 * {@code association} 事件；可以固定返回某个失败状态，用来模拟对方出错。
 */
public final class StorageScp extends ScpBase {
  private static final Logger LOG = LoggerFactory.getLogger(StorageScp.class);

  private final StorageScpOptions opts;
  private final ReceivedFileWriter writer;

  public StorageScp(StorageScpOptions opts, EventSink events, DiagnosisStore store) {
    super("dcmknife-storescp", opts.aet(), opts.bindHost(), opts.port(), opts.acceptCallingAets(), events, store);
    this.opts = opts;
    this.writer = new ReceivedFileWriter(opts.dir());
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
      String cuid = rq.getString(Tag.AffectedSOPClassUID);
      String iuid = rq.getString(Tag.AffectedSOPInstanceUID);
      String ts = pc.getTransferSyntax();
      if (opts.respondStatus() != null) {
        data.skipAll();
        rsp.setInt(Tag.Status, VR.US, opts.respondStatus());
        failed(iuid, StatusExplainer.explain(opts.respondStatus()));
        return;
      }
      try {
        Attributes ds = data.readDataset(ts);
        Attributes fmi = as.createFileMetaInformation(iuid, cuid, ts);
        String patientId = ds.getString(Tag.PatientID);
        var written = writer.write(fmi, ds, patientId, ds.getString(Tag.StudyInstanceUID),
            ds.getString(Tag.SeriesInstanceUID), iuid);
        countFileStored();
        events.emit(KnifeEvent.of("file_stored", data("path", written.path().toString(),
            "sopClassUid", cuid, "sopInstanceUid", iuid, "transferSyntaxUid", ts,
            "callingAet", as.getCallingAET(), "patientId", patientId, "duplicate", written.duplicate())));
      } catch (IOException | RuntimeException e) {
        LOG.warn("保存 {} 失败", iuid, e);
        failed(iuid, StatusExplainer.explain(Status.ProcessingFailure));
        throw new DicomServiceException(Status.ProcessingFailure, e);
      }
    }

    private void failed(String iuid, StatusInfo info) {
      countFailure();
      events.emit(KnifeEvent.of("store_failed", data("sopInstanceUid", iuid, "status", info.hex(),
          "messageZh", info.messageZh())));
    }
  }
}
