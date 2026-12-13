package io.dcmknife.core.mpps;

import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.Commands;
import org.dcm4che3.net.Dimse;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.AbstractDicomService;
import org.dcm4che3.net.service.DicomServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MPPS 的 SCP：按标准应答 N-CREATE/N-SET，保存合并后的内容，检查内容并与当前工作列表对照，发出
 * {@code mpps_received} 事件。内容问题只报告，不拒绝。
 */
public final class MppsService extends AbstractDicomService {
  private static final Logger LOG = LoggerFactory.getLogger(MppsService.class);

  private final MppsStore store;
  private final Supplier<List<Attributes>> worklist;
  private final EventSink events;
  private int created;
  private int set;
  private int rejected;

  /** @param worklist 每次收到 MPPS 时读取当前工作列表 */
  public MppsService(MppsStore store, Supplier<List<Attributes>> worklist, EventSink events) {
    super(UID.ModalityPerformedProcedureStep);
    this.store = store;
    this.worklist = worklist;
    this.events = events == null ? EventSink.NOOP : events;
  }

  public synchronized int created() {
    return created;
  }

  public synchronized int set() {
    return set;
  }

  public synchronized int rejected() {
    return rejected;
  }

  @Override
  protected void onDimseRQ(Association as, PresentationContext pc, Dimse dimse, Attributes cmd, Attributes data)
      throws IOException {
    Attributes ds = data == null ? new Attributes() : data;
    String op;
    Attributes rsp;
    MppsStore.Result r;
    try {
      switch (dimse) {
        case N_CREATE_RQ -> {
          op = "create";
          rsp = Commands.mkNCreateRSP(cmd, Status.Success);
          r = store.create(rsp.getString(Tag.AffectedSOPInstanceUID), ds);
        }
        case N_SET_RQ -> {
          op = "set";
          rsp = Commands.mkNSetRSP(cmd, Status.Success);
          r = store.set(cmd.getString(Tag.RequestedSOPInstanceUID), ds);
        }
        default -> throw new DicomServiceException(Status.UnrecognizedOperation);
      }
    } catch (KnifeException e) {
      LOG.warn("保存 MPPS 失败：{}", e.getMessage());
      throw new DicomServiceException(Status.ProcessingFailure, e.getMessage());
    }
    String iuid = rsp.getString(Tag.AffectedSOPInstanceUID);
    if (!r.ok()) {
      rsp.setInt(Tag.Status, VR.US, r.status());
      if (r.errorId() != null) {
        rsp.setInt(Tag.ErrorID, VR.US, r.errorId());
      }
    }
    as.tryWriteDimseRSP(pc, rsp);
    count(op, r.ok());
    events.emit(KnifeEvent.of("mpps_received", eventData(op, iuid, as.getRemoteAET(), r, ds)));
  }

  private synchronized void count(String op, boolean ok) {
    if (!ok) {
      rejected++;
    } else if ("create".equals(op)) {
      created++;
    } else {
      set++;
    }
  }

  private Map<String, Object> eventData(String op, String iuid, String callingAet, MppsStore.Result r,
      Attributes raw) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("op", op);
    m.put("sopInstanceUid", iuid);
    m.put("status", r.merged() == null ? raw.getString(Tag.PerformedProcedureStepStatus)
        : r.merged().getString(Tag.PerformedProcedureStepStatus));
    m.put("callingAet", callingAet);
    m.put("responseStatus", String.format(Locale.ROOT, "0x%04X", r.status()));
    List<MppsFinding> findings = new ArrayList<>();
    if (r.ok()) {
      findings.addAll(MppsChecker.check(op, r.merged()));
      MppsChecker.charset(raw).ifPresent(findings::add);
      try {
        WorklistLink.Match match = WorklistLink.match(r.merged(), worklist.get());
        Map<String, Object> wm = new LinkedHashMap<>();
        wm.put("matched", match.matched());
        wm.put("by", match.by());
        wm.put("accessionNumber", match.accessionNumber());
        wm.put("patientId", match.patientId());
        wm.put("patientName", match.patientName());
        m.put("worklistMatch", wm);
        findings.addAll(match.findings());
      } catch (KnifeException e) {
        findings.add(MppsFinding.warn("WORKLIST_UNAVAILABLE", "读取工作列表失败，无法对照：" + e.getMessage()));
      }
    } else {
      m.put("messageZh", r.messageZh());
    }
    m.put("findings", findings.stream().map(MppsService::findingData).toList());
    return m;
  }

  /**
   * 事件中的一条检查结果。与工作列表不一致时，两边的值以字段名为键嵌套给出，如
   * {@code "patientId": {"mpps": .., "worklist": ..}}：键名与患者信息字段同名，MCP 返回时按字段名遮蔽。
   */
  public static Map<String, Object> findingData(MppsFinding f) {
    Map<String, Object> fm = new LinkedHashMap<>();
    fm.put("level", f.level());
    fm.put("code", f.code());
    fm.put("messageZh", f.messageZh());
    if (f.field() != null) {
      Map<String, Object> values = new LinkedHashMap<>();
      values.put("mpps", f.mppsValue());
      values.put("worklist", f.worklistValue());
      fm.put(f.field(), values);
    }
    return fm;
  }
}
