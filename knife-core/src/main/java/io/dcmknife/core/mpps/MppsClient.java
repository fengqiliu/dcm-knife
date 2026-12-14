package io.dcmknife.core.mpps;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.StatusExplainer;
import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.net.AssociationFailure;
import io.dcmknife.core.net.Connected;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.DimseRSP;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.util.UIDUtils;

/**
 * MPPS 的 SCU：按一次检查的影像生成 MPPS，在同一条关联上发 N-CREATE（IN PROGRESS），需要时再发 N-SET
 * （COMPLETED 或 DISCONTINUED）。内容按 PS3.4 F.7.2 填写，不自动重试。
 */
public final class MppsClient {
  public static final String IN_PROGRESS = MppsStore.IN_PROGRESS;
  public static final String COMPLETED = MppsStore.COMPLETED;
  public static final String DISCONTINUED = MppsStore.DISCONTINUED;
  public static final Set<String> STATUSES = Set.of(IN_PROGRESS, COMPLETED, DISCONTINUED);

  private static final DateTimeFormatter DA = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT);
  private static final DateTimeFormatter TM = DateTimeFormatter.ofPattern("HHmmss", Locale.ROOT);
  private static final DateTimeFormatter PPS_ID = DateTimeFormatter.ofPattern("yyMMddHHmmss", Locale.ROOT);

  private MppsClient() {}

  /**
   * 一次上报的结果。{@code create}、{@code set} 为对应步骤的响应状态，没有发出或没有收到响应时为 null。
   * 不含患者姓名和 ID。
   */
  public record Result(String sopInstanceUid, String performedProcedureStepId, String requestedStatus,
      String studyInstanceUid, String accessionNumber, int instances, int series, int duplicates,
      int skippedDicomdir, StatusInfo create, StatusInfo set) {}

  public record Response(Result result, AssociationReport diagnosis) {}

  /** 把 {@code completed}、{@code in-progress} 等写法转换为标准状态值。 */
  public static String parseStatus(String value) {
    String s = value == null ? "" : value.strip().toUpperCase(Locale.ROOT).replace('-', ' ').replace('_', ' ');
    if (!STATUSES.contains(s)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "MPPS 状态只能是 completed、discontinued 或 in-progress");
    }
    return s;
  }

  public static Response report(ScuConnector connector, Node node, List<Path> paths, String status,
      StopSignal stop) {
    if (!STATUSES.contains(status)) throw new IllegalArgumentException(status);
    MppsInputs inputs = MppsInputs.scan(paths, stop);
    var now = LocalDateTime.now();
    String iuid = UIDUtils.createUID();
    String ppsId = "PPS" + now.format(PPS_ID);
    var steps = new Steps(iuid, ppsId, status, inputs);

    var rq = new AAssociateRQ();
    rq.addPresentationContext(new PresentationContext(1, UID.ModalityPerformedProcedureStep,
        UID.ExplicitVRLittleEndian, UID.ImplicitVRLittleEndian));
    Connected conn;
    try {
      conn = connector.connect(node, rq, stop);
    } catch (AssociationFailure e) {
      return new Response(steps.result(), e.report());
    }

    try (conn) {
      Association as = conn.as();
      Runnable detach = stop.onStop(as::abort);
      try {
        Attributes create = createAttributes(inputs, connector.callingAet(), ppsId, now);
        steps.create = steps.read(as.ncreate(UID.ModalityPerformedProcedureStep, iuid, create, null));
        if (!accepted(steps.create)) {
          conn.report().failed(ErrorCode.DIMSE_FAILURE.toError(failure("N-CREATE", steps.create, steps.comment)));
        } else if (!IN_PROGRESS.equals(status)) {
          if (stop.stopped()) {
            conn.report().failed(stopped(iuid));
          } else {
            Attributes set = setAttributes(inputs, status, LocalDateTime.now());
            steps.set = steps.read(as.nset(UID.ModalityPerformedProcedureStep, iuid, set, null));
            if (!accepted(steps.set)) {
              conn.report().failed(ErrorCode.DIMSE_FAILURE.toError(failure("N-SET", steps.set, steps.comment)
                  + "；MPPS " + iuid + " 仍为 IN PROGRESS，请用该 UID 核对 RIS 日志"));
            }
          }
        }
        conn.report().operationDone();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        as.abort();
        conn.report().failed(stopped(iuid));
      } catch (IOException e) {
        conn.report().failed(e);
      } finally {
        detach.run();
      }
      // 停止发生在某一步完成之前时记为已停止；对方已拒绝的步骤保留原错误。
      boolean unfinished = steps.create == null
          || accepted(steps.create) && steps.set == null && !IN_PROGRESS.equals(status);
      if (stop.stopped() && unfinished) {
        conn.report().failed(stopped(iuid));
      }
      return new Response(steps.result(), conn.finish());
    }
  }

  private static KnifeError stopped(String iuid) {
    return ErrorCode.STOPPED.toError("已停止上报 MPPS " + iuid + "，RIS 中可能已有未完成的记录");
  }

  /** 已发出的步骤与收到的状态。 */
  private static final class Steps {
    final String iuid;
    final String ppsId;
    final String status;
    final MppsInputs inputs;
    StatusInfo create;
    StatusInfo set;
    String comment;

    Steps(String iuid, String ppsId, String status, MppsInputs inputs) {
      this.iuid = iuid;
      this.ppsId = ppsId;
      this.status = status;
      this.inputs = inputs;
    }

    Result result() {
      Attributes f = inputs.first();
      return new Result(iuid, ppsId, status, f.getString(Tag.StudyInstanceUID), f.getString(Tag.AccessionNumber),
          inputs.instances(), inputs.series().size(), inputs.duplicates(), inputs.skippedDicomdir(), create, set);
    }

    /** 等待响应；记录对方的 Error Comment，供失败说明使用。 */
    StatusInfo read(DimseRSP rsp) throws IOException, InterruptedException {
      if (!rsp.next()) return null;
      Attributes cmd = rsp.getCommand();
      comment = cmd.getString(Tag.ErrorComment);
      int code = cmd.getInt(Tag.Status, -1);
      return code < 0 ? null : StatusExplainer.explain(code);
    }
  }

  /** 成功和警告都表示对方已受理。 */
  static boolean accepted(StatusInfo s) {
    return s != null && (s.category() == StatusInfo.Category.SUCCESS || s.category() == StatusInfo.Category.WARNING);
  }

  private static String failure(String op, StatusInfo s, String comment) {
    if (s == null) return op + " 缺少响应状态";
    String text = op + " 状态 " + s.hex() + "，" + s.messageZh();
    return comment == null || comment.isBlank() ? text : text + "；对方说明：" + comment.strip();
  }

  /** N-CREATE 的属性（PS3.4 表 F.7.2-1）：1 类属性必填，2 类属性没有值时留空。 */
  static Attributes createAttributes(MppsInputs inputs, String stationAet, String ppsId, LocalDateTime start) {
    Attributes f = inputs.first();
    var a = new Attributes();
    String[] charset = f.getStrings(Tag.SpecificCharacterSet);
    if (charset != null && charset.length > 0) a.setSpecificCharacterSet(charset);
    copy(a, f, Tag.PatientName, VR.PN);
    copy(a, f, Tag.PatientID, VR.LO);
    if (f.containsValue(Tag.IssuerOfPatientID)) copy(a, f, Tag.IssuerOfPatientID, VR.LO);
    copy(a, f, Tag.PatientBirthDate, VR.DA);
    copy(a, f, Tag.PatientSex, VR.CS);
    a.newSequence(Tag.ReferencedPatientSequence, 0);

    Attributes request = first(f.getSequence(Tag.RequestAttributesSequence));
    var step = new Attributes();
    step.setString(Tag.StudyInstanceUID, VR.UI, f.getString(Tag.StudyInstanceUID));
    step.newSequence(Tag.ReferencedStudySequence, 0);
    copy(step, f, Tag.AccessionNumber, VR.SH);
    copy(step, request, Tag.RequestedProcedureID, VR.SH);
    copy(step, request, Tag.RequestedProcedureDescription, VR.LO);
    copy(step, request, Tag.ScheduledProcedureStepID, VR.SH);
    copy(step, request, Tag.ScheduledProcedureStepDescription, VR.LO);
    step.newSequence(Tag.ScheduledProtocolCodeSequence, 0);
    a.newSequence(Tag.ScheduledStepAttributesSequence, 1).add(step);

    a.setString(Tag.PerformedProcedureStepID, VR.SH, ppsId);
    a.setString(Tag.PerformedStationAETitle, VR.AE, stationAet);
    a.setNull(Tag.PerformedStationName, VR.SH);
    a.setNull(Tag.PerformedLocation, VR.SH);
    a.setString(Tag.PerformedProcedureStepStartDate, VR.DA, start.format(DA));
    a.setString(Tag.PerformedProcedureStepStartTime, VR.TM, start.format(TM));
    a.setString(Tag.PerformedProcedureStepStatus, VR.CS, IN_PROGRESS);
    copy(a, f, Tag.StudyDescription, Tag.PerformedProcedureStepDescription, VR.LO);
    a.setNull(Tag.PerformedProcedureTypeDescription, VR.LO);
    a.newSequence(Tag.ProcedureCodeSequence, 0);
    a.setNull(Tag.PerformedProcedureStepEndDate, VR.DA);
    a.setNull(Tag.PerformedProcedureStepEndTime, VR.TM);
    a.setString(Tag.Modality, VR.CS, inputs.modality());
    copy(a, f, Tag.StudyID, VR.SH);
    a.newSequence(Tag.PerformedProtocolCodeSequence, 0);
    a.newSequence(Tag.PerformedSeriesSequence, 0);
    return a;
  }

  /** N-SET 的属性：最终状态、结束时间和 Performed Series Sequence。 */
  static Attributes setAttributes(MppsInputs inputs, String status, LocalDateTime end) {
    var a = new Attributes();
    String[] charset = inputs.first().getStrings(Tag.SpecificCharacterSet);
    if (charset != null && charset.length > 0) a.setSpecificCharacterSet(charset);
    a.setString(Tag.PerformedProcedureStepStatus, VR.CS, status);
    a.setString(Tag.PerformedProcedureStepEndDate, VR.DA, end.format(DA));
    a.setString(Tag.PerformedProcedureStepEndTime, VR.TM, end.format(TM));
    Sequence performed = a.newSequence(Tag.PerformedSeriesSequence, inputs.series().size());
    for (var s : inputs.series()) {
      Attributes h = s.header();
      var item = new Attributes();
      copy(item, h, Tag.PerformingPhysicianName, VR.PN);
      item.setString(Tag.ProtocolName, VR.LO, protocol(h));
      copy(item, h, Tag.OperatorsName, VR.PN);
      item.setString(Tag.SeriesInstanceUID, VR.UI, s.seriesInstanceUid());
      copy(item, h, Tag.SeriesDescription, VR.LO);
      item.setNull(Tag.RetrieveAETitle, VR.AE);
      long images = s.instances().stream().filter(MppsInputs.Instance::image).count();
      Sequence image = item.newSequence(Tag.ReferencedImageSequence, (int) images);
      Sequence other = item.newSequence(Tag.ReferencedNonImageCompositeSOPInstanceSequence,
          s.instances().size() - (int) images);
      for (var i : s.instances()) {
        var ref = new Attributes(2);
        ref.setString(Tag.ReferencedSOPClassUID, VR.UI, i.sopClassUid());
        ref.setString(Tag.ReferencedSOPInstanceUID, VR.UI, i.sopInstanceUid());
        (i.image() ? image : other).add(ref);
      }
      performed.add(item);
    }
    return a;
  }

  /** Protocol Name 在 Performed Series Sequence 中是 1 类属性：没有时依次用序列描述、模态代替。 */
  private static String protocol(Attributes h) {
    for (int tag : new int[] {Tag.ProtocolName, Tag.SeriesDescription, Tag.Modality}) {
      String v = h.getString(tag);
      if (v != null && !v.isBlank()) return v.strip();
    }
    return "UNKNOWN";
  }

  private static Attributes first(Sequence seq) {
    return seq == null || seq.isEmpty() ? new Attributes() : seq.getFirst();
  }

  private static void copy(Attributes to, Attributes from, int tag, VR vr) {
    copy(to, from, tag, tag, vr);
  }

  private static void copy(Attributes to, Attributes from, int fromTag, int toTag, VR vr) {
    String[] v = from.getStrings(fromTag);
    if (v == null || v.length == 0) {
      to.setNull(toTag, vr);
    } else {
      to.setString(toTag, vr, v);
    }
  }
}
