package io.dcmknife.core.qr;

import org.dcm4che3.data.Tag;

/** 查询层级：各级支持匹配和返回的属性、唯一键及其在索引表中的列。 */
enum QrLevel {
  PATIENT("patient_id", Tag.PatientID, Tag.PatientName, Tag.PatientID, Tag.IssuerOfPatientID, Tag.PatientBirthDate,
      Tag.PatientSex, Tag.NumberOfPatientRelatedStudies, Tag.NumberOfPatientRelatedSeries,
      Tag.NumberOfPatientRelatedInstances),
  STUDY("study_iuid", Tag.StudyInstanceUID, Tag.StudyInstanceUID, Tag.StudyDate, Tag.StudyTime, Tag.AccessionNumber,
      Tag.StudyID, Tag.StudyDescription, Tag.ReferringPhysicianName, Tag.ModalitiesInStudy,
      Tag.NumberOfStudyRelatedSeries, Tag.NumberOfStudyRelatedInstances),
  SERIES("series_iuid", Tag.SeriesInstanceUID, Tag.SeriesInstanceUID, Tag.Modality, Tag.SeriesNumber,
      Tag.SeriesDescription, Tag.SeriesDate, Tag.SeriesTime, Tag.BodyPartExamined,
      Tag.NumberOfSeriesRelatedInstances),
  IMAGE("sop_iuid", Tag.SOPInstanceUID, Tag.SOPInstanceUID, Tag.SOPClassUID, Tag.InstanceNumber, Tag.ContentDate,
      Tag.ContentTime, Tag.NumberOfFrames, Tag.Rows, Tag.Columns);

  /** Study Root 在 STUDY 级附带的患者属性（不含患者级统计）。 */
  static final int[] STUDY_ROOT_PATIENT = {Tag.PatientName, Tag.PatientID, Tag.IssuerOfPatientID,
      Tag.PatientBirthDate, Tag.PatientSex};

  final String column;
  final int uniqueKey;
  final int[] tags;

  QrLevel(String column, int uniqueKey, int... tags) {
    this.column = column;
    this.uniqueKey = uniqueKey;
    this.tags = tags;
  }

  static QrLevel parse(String value) {
    if (value == null) {
      return null;
    }
    return switch (value.strip()) {
      case "PATIENT" -> PATIENT;
      case "STUDY" -> STUDY;
      case "SERIES" -> SERIES;
      case "IMAGE" -> IMAGE;
      default -> null;
    };
  }
}
