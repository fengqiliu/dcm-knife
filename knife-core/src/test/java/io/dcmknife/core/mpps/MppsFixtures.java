package io.dcmknife.core.mpps;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomOutputStream;

/** 测试用的 MPPS 数据集。 */
final class MppsFixtures {
  private MppsFixtures() {}

  /** 内容完整的 N-CREATE 数据集（IN PROGRESS）。 */
  static Attributes create(String accession, String patientId, String patientName, String studyUid) {
    Attributes a = new Attributes();
    a.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    a.setString(Tag.PatientName, VR.PN, patientName);
    a.setString(Tag.PatientID, VR.LO, patientId);
    a.setString(Tag.PerformedProcedureStepID, VR.SH, "PPS1");
    a.setString(Tag.PerformedStationAETitle, VR.AE, "CT01");
    a.setString(Tag.PerformedProcedureStepStartDate, VR.DA, "20261213");
    a.setString(Tag.PerformedProcedureStepStartTime, VR.TM, "090000");
    a.setString(Tag.PerformedProcedureStepEndDate, VR.DA, (String) null);
    a.setString(Tag.PerformedProcedureStepEndTime, VR.TM, (String) null);
    a.setString(Tag.PerformedProcedureStepStatus, VR.CS, "IN PROGRESS");
    a.setString(Tag.Modality, VR.CS, "CT");
    Sequence sps = a.newSequence(Tag.ScheduledStepAttributesSequence, 1);
    Attributes item = new Attributes();
    item.setString(Tag.AccessionNumber, VR.SH, accession);
    item.setString(Tag.StudyInstanceUID, VR.UI, studyUid);
    item.setString(Tag.ScheduledProcedureStepID, VR.SH, "SPS0001");
    sps.add(item);
    a.newSequence(Tag.PerformedSeriesSequence, 0);
    return a;
  }

  static Attributes create() {
    return create("ACC0001", "P0001", "张三", "1.2.3.4");
  }

  /** N-SET：改为 COMPLETED，带结束时间和一个序列。 */
  static Attributes complete() {
    Attributes a = new Attributes();
    a.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    a.setString(Tag.PerformedProcedureStepStatus, VR.CS, "COMPLETED");
    a.setString(Tag.PerformedProcedureStepEndDate, VR.DA, "20261213");
    a.setString(Tag.PerformedProcedureStepEndTime, VR.TM, "093000");
    Sequence series = a.newSequence(Tag.PerformedSeriesSequence, 1);
    Attributes s = new Attributes();
    s.setString(Tag.SeriesInstanceUID, VR.UI, "1.2.3.4.5");
    s.setString(Tag.Modality, VR.CS, "CT");
    series.add(s);
    return a;
  }

  /** 经过编码和解码，字符串值变回原始字节（与网络收到的一样）。 */
  static Attributes roundTrip(Attributes a) {
    try {
      var out = new ByteArrayOutputStream();
      try (var dos = new DicomOutputStream(out, UID.ExplicitVRLittleEndian)) {
        dos.writeDataset(null, a);
      }
      try (var in = new DicomInputStream(new ByteArrayInputStream(out.toByteArray()), UID.ExplicitVRLittleEndian)) {
        return in.readDataset();
      }
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
