package io.dcmknife.core.mpps;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiPredicate;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.Tag;

/**
 * 把 MPPS 与当前工作列表对照：取 Scheduled Step Attributes Sequence 的每一项，依次按 Accession Number、
 * Scheduled Procedure Step ID、Study Instance UID 查找；找到时核对患者 ID、患者姓名、Study Instance UID。
 */
public final class WorklistLink {
  /**
   * 对照结果。{@code accessionNumber}、{@code patientId}、{@code patientName} 取自 MPPS（设备发来的值）。
   *
   * @param by {@code accessionNumber}、{@code scheduledProcedureStepId}、{@code studyInstanceUid}，未找到时为 null
   */
  public record Match(boolean matched, String by, String accessionNumber, String patientId, String patientName,
      List<MppsFinding> findings) {
    public Match {
      findings = List.copyOf(findings);
    }
  }

  private WorklistLink() {}

  public static Match match(Attributes mpps, List<Attributes> worklist) {
    String patientId = mpps.getString(Tag.PatientID);
    String patientName = mpps.getString(Tag.PatientName);
    Sequence steps = mpps.getSequence(Tag.ScheduledStepAttributesSequence);
    String firstAccession = null;
    List<MppsFinding> findings = new ArrayList<>();
    if (steps != null) {
      for (Attributes step : steps) {
        String acc = step.getString(Tag.AccessionNumber);
        if (firstAccession == null) {
          firstAccession = acc;
        }
        String spsId = step.getString(Tag.ScheduledProcedureStepID);
        String study = step.getString(Tag.StudyInstanceUID);
        String by = null;
        List<Attributes> hits = List.of();
        if (!blank(acc)) {
          hits = find(worklist, acc, (e, v) -> v.equals(e.getString(Tag.AccessionNumber)));
          by = "accessionNumber";
        }
        if (hits.isEmpty() && !blank(spsId)) {
          hits = find(worklist, spsId, WorklistLink::hasSpsId);
          by = "scheduledProcedureStepId";
        }
        if (hits.isEmpty() && !blank(study)) {
          hits = find(worklist, study, (e, v) -> v.equals(e.getString(Tag.StudyInstanceUID)));
          by = "studyInstanceUid";
        }
        if (hits.isEmpty()) {
          continue;
        }
        Attributes entry = hits.getFirst();
        if (hits.size() > 1) {
          findings.add(MppsFinding.warn("MULTIPLE_MATCHES", "工作列表中有 " + hits.size() + " 条按 " + label(by)
              + " 命中，取第一条对照；请检查工作列表中是否有重复的预约"));
        }
        compare(findings, "PATIENT_ID_MISMATCH", "患者 ID", "patientId", patientId, entry.getString(Tag.PatientID));
        compare(findings, "PATIENT_NAME_MISMATCH", "患者姓名", "patientName", normalizeName(patientName),
            normalizeName(entry.getString(Tag.PatientName)));
        compare(findings, "STUDY_UID_MISMATCH", "Study Instance UID", "studyInstanceUid", study,
            entry.getString(Tag.StudyInstanceUID));
        return new Match(true, by, blank(acc) ? firstAccession : acc, patientId, patientName, findings);
      }
    }
    findings.add(MppsFinding.warn("UNSCHEDULED", "工作列表中找不到对应的预约（未排程检查）。IHE 允许未排程检查，"
        + "但这常是 Accession Number 传错或设备没有从工作列表取数据的信号"));
    return new Match(false, null, firstAccession, patientId, patientName, findings);
  }

  private static List<Attributes> find(List<Attributes> worklist, String value,
      BiPredicate<Attributes, String> test) {
    return worklist.stream().filter(e -> test.test(e, value)).toList();
  }

  private static boolean hasSpsId(Attributes entry, String spsId) {
    Sequence sps = entry.getSequence(Tag.ScheduledProcedureStepSequence);
    return sps != null && sps.stream().anyMatch(it -> spsId.equals(it.getString(Tag.ScheduledProcedureStepID)));
  }

  /** 不一致时记一条错误：说明中不写具体值（可能是患者信息），两边的值放在 {@code field} 等结构化字段中。 */
  private static void compare(List<MppsFinding> out, String code, String what, String field, String mpps,
      String worklist) {
    if (blank(mpps) || blank(worklist) || Objects.equals(mpps, worklist)) {
      return;
    }
    out.add(new MppsFinding("error", code, "MPPS 中的" + what + "与工作列表不一致；设备可能手工改过患者信息或选错了预约",
        field, mpps, worklist));
  }

  /** 姓名比较时忽略首尾空格和末尾多余的 ^。 */
  private static String normalizeName(String name) {
    if (name == null) {
      return null;
    }
    String s = name.strip();
    while (s.endsWith("^")) {
      s = s.substring(0, s.length() - 1);
    }
    return s;
  }

  private static String label(String by) {
    return switch (by) {
      case "accessionNumber" -> "Accession Number";
      case "scheduledProcedureStepId" -> "Scheduled Procedure Step ID";
      default -> "Study Instance UID";
    };
  }

  private static boolean blank(String s) {
    return s == null || s.isBlank();
  }
}
