package io.dcmknife.core.mpps;

import io.dcmknife.core.charset.CharsetDiagnoser;
import io.dcmknife.core.charset.CharsetReport;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.Tag;

/** 按 PS3.4 F.7.2 检查 MPPS 的内容；只报告问题，不拒绝。 */
public final class MppsChecker {
  private MppsChecker() {}

  /**
   * 检查合并后的 MPPS。{@code op} 为 {@code create} 时检查 N-CREATE 的 1 类属性；状态为 COMPLETED 或
   * DISCONTINUED 时检查结束时间，COMPLETED 时还检查 Performed Series Sequence。
   */
  public static List<MppsFinding> check(String op, Attributes merged) {
    List<MppsFinding> out = new ArrayList<>();
    if ("create".equals(op)) {
      required(out, merged, Tag.PerformedProcedureStepID, "MISSING_PPS_ID", "Performed Procedure Step ID (0040,0253)");
      required(out, merged, Tag.PerformedStationAETitle, "MISSING_STATION_AET",
          "Performed Station AE Title (0040,0241)");
      required(out, merged, Tag.PerformedProcedureStepStartDate, "MISSING_START_DATE",
          "Performed Procedure Step Start Date (0040,0244)");
      required(out, merged, Tag.PerformedProcedureStepStartTime, "MISSING_START_TIME",
          "Performed Procedure Step Start Time (0040,0245)");
      required(out, merged, Tag.Modality, "MISSING_MODALITY", "Modality (0008,0060)");
      Sequence sps = merged.getSequence(Tag.ScheduledStepAttributesSequence);
      if (sps == null || sps.isEmpty()) {
        out.add(MppsFinding.error("MISSING_SCHEDULED_STEP", "N-CREATE 缺少 Scheduled Step Attributes Sequence "
            + "(0040,0270)，RIS 无法把这次检查对应到预约；请检查设备的 MPPS 设置"));
      } else if (sps.stream().anyMatch(it -> !it.containsValue(Tag.StudyInstanceUID))) {
        out.add(MppsFinding.error("MISSING_STUDY_UID", "Scheduled Step Attributes Sequence 中缺少 Study Instance UID "
            + "(0020,000D)，这是 1 类属性；RIS 无法关联检查"));
      }
    }
    String state = merged.getString(Tag.PerformedProcedureStepStatus);
    if (MppsStore.COMPLETED.equals(state) || MppsStore.DISCONTINUED.equals(state)) {
      List<String> missing = new ArrayList<>();
      if (!merged.containsValue(Tag.PerformedProcedureStepEndDate)) {
        missing.add("End Date (0040,0250)");
      }
      if (!merged.containsValue(Tag.PerformedProcedureStepEndTime)) {
        missing.add("End Time (0040,0251)");
      }
      if (!missing.isEmpty()) {
        out.add(MppsFinding.error("MISSING_END_DATETIME", "状态为 " + state + " 时必须带结束日期和时间，缺少 "
            + String.join("、", missing) + "；RIS 可能因此不认这次完成"));
      }
    }
    if (MppsStore.COMPLETED.equals(state)) {
      Sequence series = merged.getSequence(Tag.PerformedSeriesSequence);
      if (series == null || series.isEmpty()) {
        out.add(MppsFinding.warn("EMPTY_PERFORMED_SERIES", "状态为 COMPLETED，但 Performed Series Sequence 为空，"
            + "没有列出做了哪些序列；RIS 无法核对影像数量"));
      }
    }
    return out;
  }

  /** 对收到的原始数据集做字符集诊断：声明与内容不符为 error，未声明却含非 ASCII 为 warn。 */
  public static Optional<MppsFinding> charset(Attributes raw) {
    CharsetReport r;
    try {
      r = CharsetDiagnoser.diagnose(raw);
    } catch (RuntimeException e) {
      return Optional.empty();
    }
    return switch (r.verdict()) {
      case MISMATCH_SUSPECTED -> Optional.of(MppsFinding.error("CHARSET_MISMATCH", r.messageZh()));
      case UNDECLARED_NON_ASCII -> Optional.of(MppsFinding.warn("CHARSET_UNDECLARED", r.messageZh()));
      default -> Optional.empty();
    };
  }

  private static void required(List<MppsFinding> out, Attributes a, int tag, String code, String name) {
    if (!a.containsValue(tag)) {
      out.add(MppsFinding.error(code, "N-CREATE 缺少 1 类属性 " + name + "；请检查设备的 MPPS 设置"));
    }
  }
}
