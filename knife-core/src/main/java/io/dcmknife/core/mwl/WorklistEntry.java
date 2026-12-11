package io.dcmknife.core.mwl;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;

/**
 * 一条工作列表数据。字段名即 JSON 的键和 CSV 的表头。预约步骤（SPS）的字段放在
 * ScheduledProcedureStepSequence 的项目中。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WorklistEntry(
    String patientName,
    String patientId,
    String patientBirthDate,
    String patientSex,
    String accessionNumber,
    String requestedProcedureId,
    String requestedProcedureDescription,
    String studyInstanceUid,
    String referringPhysicianName,
    String scheduledStationAet,
    String modality,
    String scheduledStartDate,
    String scheduledStartTime,
    String scheduledProcedureStepId,
    String scheduledProcedureStepDescription,
    String specificCharacterSet) {

  public static final String DEFAULT_CHARSET = "ISO_IR 192";

  public WorklistEntry {
    specificCharacterSet = blank(specificCharacterSet) ? DEFAULT_CHARSET : specificCharacterSet;
  }

  public WorklistEntry withStudyInstanceUid(String uid) {
    return new WorklistEntry(patientName, patientId, patientBirthDate, patientSex, accessionNumber,
        requestedProcedureId, requestedProcedureDescription, uid, referringPhysicianName, scheduledStationAet,
        modality, scheduledStartDate, scheduledStartTime, scheduledProcedureStepId,
        scheduledProcedureStepDescription, specificCharacterSet);
  }

  public Attributes toAttributes() {
    var a = new Attributes();
    a.setString(Tag.SpecificCharacterSet, VR.CS, specificCharacterSet);
    put(a, Tag.PatientName, VR.PN, patientName);
    put(a, Tag.PatientID, VR.LO, patientId);
    put(a, Tag.PatientBirthDate, VR.DA, patientBirthDate);
    put(a, Tag.PatientSex, VR.CS, patientSex);
    put(a, Tag.AccessionNumber, VR.SH, accessionNumber);
    put(a, Tag.RequestedProcedureID, VR.SH, requestedProcedureId);
    put(a, Tag.RequestedProcedureDescription, VR.LO, requestedProcedureDescription);
    put(a, Tag.StudyInstanceUID, VR.UI, studyInstanceUid);
    put(a, Tag.ReferringPhysicianName, VR.PN, referringPhysicianName);
    var sps = new Attributes();
    put(sps, Tag.ScheduledStationAETitle, VR.AE, scheduledStationAet);
    put(sps, Tag.Modality, VR.CS, modality);
    put(sps, Tag.ScheduledProcedureStepStartDate, VR.DA, scheduledStartDate);
    put(sps, Tag.ScheduledProcedureStepStartTime, VR.TM, scheduledStartTime);
    put(sps, Tag.ScheduledProcedureStepID, VR.SH, scheduledProcedureStepId);
    put(sps, Tag.ScheduledProcedureStepDescription, VR.LO, scheduledProcedureStepDescription);
    a.newSequence(Tag.ScheduledProcedureStepSequence, 1).add(sps);
    return a;
  }

  /** 空值也写成空元素：匹配时"有这个属性但为空"和"没有这个属性"在 DICOM 中含义相同，响应里需要它们出现。 */
  private static void put(Attributes a, int tag, VR vr, String value) {
    if (blank(value)) {
      a.setNull(tag, vr);
    } else {
      a.setString(tag, vr, value.strip());
    }
  }

  static boolean blank(String s) {
    return s == null || s.isBlank();
  }
}
