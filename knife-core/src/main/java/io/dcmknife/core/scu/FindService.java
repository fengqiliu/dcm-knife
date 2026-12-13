package io.dcmknife.core.scu;

import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.dicom.AttributesJson;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.AssociationFailure;
import io.dcmknife.core.net.Connected;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.DimseRSPHandler;
import org.dcm4che3.net.Priority;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;

/** C-FIND（Patient/Study/Series/Image 层级和 Modality Worklist）。收到 maxResults 条后发送 C-CANCEL。 */
public class FindService {
  private final StopSignal stop;

  public FindService() {
    this(StopSignal.NEVER);
  }

  public FindService(StopSignal stop) {
    this.stop = stop;
  }
  static final String SPS = "ScheduledProcedureStepSequence[0].";

  static final Map<Level, List<String>> DEFAULT_RETURN_KEYS = Map.of(
      Level.PATIENT, List.of("PatientName", "PatientID", "PatientBirthDate", "PatientSex",
          "NumberOfPatientRelatedStudies"),
      Level.STUDY, List.of("StudyInstanceUID", "StudyDate", "StudyTime", "AccessionNumber", "PatientName",
          "PatientID", "StudyID", "StudyDescription", "ModalitiesInStudy", "NumberOfStudyRelatedInstances"),
      Level.SERIES, List.of("StudyInstanceUID", "SeriesInstanceUID", "SeriesNumber", "Modality",
          "SeriesDescription", "NumberOfSeriesRelatedInstances"),
      Level.IMAGE, List.of("StudyInstanceUID", "SeriesInstanceUID", "SOPInstanceUID", "SOPClassUID",
          "InstanceNumber"),
      Level.MWL, List.of("PatientName", "PatientID", "PatientBirthDate", "PatientSex", "AccessionNumber",
          "RequestedProcedureID", "RequestedProcedureDescription", "StudyInstanceUID",
          SPS + "Modality", SPS + "ScheduledStationAETitle", SPS + "ScheduledProcedureStepStartDate",
          SPS + "ScheduledProcedureStepStartTime", SPS + "ScheduledProcedureStepID",
          SPS + "ScheduledProcedureStepDescription"));

  /** MWL 查询时会自动放进 SPS 项目的键。 */
  static final Set<Integer> SPS_KEYS = Set.of(Tag.Modality, Tag.ScheduledStationAETitle,
      Tag.ScheduledProcedureStepStartDate, Tag.ScheduledProcedureStepStartTime, Tag.ScheduledProcedureStepID,
      Tag.ScheduledPerformingPhysicianName);

  /**
   * @param finalStatus 最终响应的状态，关联没有建立或中途出错时为 null
   * @param error 失败原因（关联失败、DIMSE 失败），成功时为 null
   */
  public record FindResult(String level, String sopClassUid, int count, boolean truncated,
      List<Map<String, Object>> matches, StatusInfo finalStatus, AssociationReport report, KnifeError error) {}

  public FindResult find(ScuConnector connector, FindRequest req) {
    String cuid = sopClass(req);
    Attributes keys = buildKeys(req);
    var rq = new AAssociateRQ();
    rq.addPresentationContext(new PresentationContext(1, cuid, UID.ExplicitVRLittleEndian,
        UID.ImplicitVRLittleEndian));
    String level = req.level().name();
    Connected conn;
    try {
      conn = connector.connect(req.node(), rq, stop);
    } catch (AssociationFailure f) {
      return new FindResult(level, cuid, 0, false, List.of(), null, f.report(), f.error());
    }
    try (conn) {
      var handler = new Collector(conn.as(), req.maxResults());
      KnifeError error = null;
      Runnable detach = stop.onStop(conn.as()::abort);
      try {
        Association as = conn.as();
        String ts = as.getTransferSyntaxesFor(cuid).iterator().next();
        as.cfind(cuid, Priority.NORMAL, keys, ts, handler);
        as.waitForOutstandingRSP();
        conn.report().operationDone();
        if (handler.finalStatus == null) {
          error = ErrorCode.PEER_CLOSED.toError("没有收到最终响应");
          conn.report().failed(error);
        } else if (handler.finalStatus.category() == StatusInfo.Category.FAILURE) {
          StatusInfo s = handler.finalStatus;
          error = ErrorCode.DIMSE_FAILURE.toError("C-FIND 状态 " + s.hex() + "：" + s.messageZh());
          conn.report().failed(error);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        conn.report().failed(e);
        error = conn.report().error();
      } catch (Exception e) {
        conn.report().failed(e);
        error = conn.report().error();
      } finally {
        detach.run();
      }
      if (error != null && stop.stopped()) {
        error = ErrorCode.STOPPED.toError("已按要求停止，关联已中止");
        conn.report().failed(error);
      }
      AssociationReport report = conn.finish();
      List<Map<String, Object>> matches;
      synchronized (handler.matches) {
        matches = List.copyOf(handler.matches);
      }
      return new FindResult(level, cuid, matches.size(), handler.truncated, matches, handler.finalStatus, report,
          error);
    }
  }

  static String sopClass(FindRequest req) {
    if (req.level() == Level.MWL) {
      return UID.ModalityWorklistInformationModelFind;
    }
    String model = req.model() == null ? null : req.model().toLowerCase(Locale.ROOT);
    if (model != null && !model.equals("study-root") && !model.equals("patient-root")) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--model 只能是 study-root 或 patient-root");
    }
    if (req.level() == Level.PATIENT || "patient-root".equals(model)) {
      return UID.PatientRootQueryRetrieveInformationModelFind;
    }
    return UID.StudyRootQueryRetrieveInformationModelFind;
  }

  /** 先放返回键（空值），再放匹配键；MWL 的 SPS 键自动归位；有非 ASCII 值时声明 ISO_IR 192。 */
  static Attributes buildKeys(FindRequest req) {
    var keys = new Attributes();
    boolean nonAscii = req.keys().values().stream().anyMatch(v -> v != null && v.chars().anyMatch(c -> c > 0x7F));
    if (nonAscii) {
      keys.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    }
    if (req.level() != Level.MWL) {
      keys.setString(Tag.QueryRetrieveLevel, VR.CS, req.level().name());
    }
    for (String k : DEFAULT_RETURN_KEYS.get(req.level())) {
      TagPath.parse(k).set(keys, "");
    }
    for (TagPath p : req.returnKeys()) {
      place(req, p).set(keys, "");
    }
    for (Map.Entry<TagPath, String> e : req.keys().entrySet()) {
      place(req, e.getKey()).set(keys, e.getValue() == null ? "" : e.getValue());
    }
    return keys;
  }

  private static TagPath place(FindRequest req, TagPath p) {
    if (req.level() == Level.MWL && p.isTopLevel() && SPS_KEYS.contains(p.leafTag())) {
      return TagPath.parse(SPS + p);
    }
    return p;
  }

  /** 收集 pending 响应；达到上限后发送一次 C-CANCEL，之后到达的结果丢弃。 */
  private static final class Collector extends DimseRSPHandler {
    final List<Map<String, Object>> matches = Collections.synchronizedList(new ArrayList<>());
    private final Association as;
    private final int max;
    volatile boolean truncated;
    volatile StatusInfo finalStatus;

    Collector(Association as, int max) {
      super(as.nextMessageID());
      this.as = as;
      this.max = max;
    }

    @Override
    public void onDimseRSP(Association a, Attributes cmd, Attributes data) {
      super.onDimseRSP(a, cmd, data);
      int status = cmd.getInt(Tag.Status, -1);
      if (Status.isPending(status)) {
        if (data != null && matches.size() < max) {
          matches.add(AttributesJson.toSimpleMap(data));
          if (matches.size() == max && !truncated) {
            truncated = true;
            try {
              cancel(as);
            } catch (java.io.IOException e) {
              // 发不出取消请求时等对方发完，多出的结果丢弃
            }
          }
        }
      } else {
        finalStatus = StatusExplainer.explain(status);
      }
    }
  }
}
