package io.dcmknife.core.scp;

import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.PDVInputStream;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.DicomServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 保存收到的一个影像并发出 {@code file_stored}/{@code store_failed} 事件。Storage SCP 和 C-GET 收图共用，
 * 事件字段只在这里定义。
 */
public final class InstanceReceiver {
  private static final Logger LOG = LoggerFactory.getLogger(InstanceReceiver.class);

  private final ReceivedFileWriter writer;
  private final EventSink events;

  public InstanceReceiver(ReceivedFileWriter writer, EventSink events) {
    this.writer = writer;
    this.events = events == null ? EventSink.NOOP : events;
  }

  /**
   * 读取数据集并落盘，成功时发 {@code file_stored} 并返回保存结果；失败时发 {@code store_failed}，
   * 抛出 {@code ProcessingFailure} 状态的异常。
   */
  public ReceivedFileWriter.Written receive(Association as, PresentationContext pc, Attributes rq,
      PDVInputStream data) throws DicomServiceException {
    String cuid = rq.getString(Tag.AffectedSOPClassUID);
    String iuid = rq.getString(Tag.AffectedSOPInstanceUID);
    String ts = pc.getTransferSyntax();
    try {
      Attributes ds = data.readDataset(ts);
      Attributes fmi = as.createFileMetaInformation(iuid, cuid, ts);
      String patientId = ds.getString(Tag.PatientID);
      var written = writer.write(fmi, ds, patientId, ds.getString(Tag.StudyInstanceUID),
          ds.getString(Tag.SeriesInstanceUID), iuid);
      Map<String, Object> fields = new LinkedHashMap<>();
      fields.put("path", written.path().toString());
      fields.put("sopClassUid", cuid);
      fields.put("sopInstanceUid", iuid);
      fields.put("transferSyntaxUid", ts);
      fields.put("callingAet", as.getRemoteAET());
      fields.put("patientId", patientId);
      fields.put("duplicate", written.duplicate());
      events.emit(KnifeEvent.of("file_stored", fields));
      return written;
    } catch (IOException | RuntimeException e) {
      LOG.warn("保存 {} 失败", iuid, e);
      storeFailed(iuid, StatusExplainer.explain(Status.ProcessingFailure));
      throw new DicomServiceException(Status.ProcessingFailure, e);
    }
  }

  /** 发 {@code store_failed} 事件（也用于模拟固定失败状态）。 */
  public void storeFailed(String iuid, StatusInfo info) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("sopInstanceUid", iuid);
    fields.put("status", info.hex());
    fields.put("messageZh", info.messageZh());
    events.emit(KnifeEvent.of("store_failed", fields));
  }
}
