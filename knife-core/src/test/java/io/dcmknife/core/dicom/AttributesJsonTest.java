package io.dcmknife.core.dicom;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;

class AttributesJsonTest {
  @Test
  void keywordsMultiValuesSequencesAndPrivateTags() {
    var a = new Attributes();
    a.setString(Tag.PatientName, VR.PN, "张三");
    a.setString(Tag.ImageType, VR.CS, "ORIGINAL", "PRIMARY");
    a.setNull(Tag.AccessionNumber, VR.SH);
    a.setString("ACME", 0x00091001, VR.LO, "x");
    var item = new Attributes();
    item.setString(Tag.Modality, VR.CS, "CT");
    a.newSequence(Tag.ScheduledProcedureStepSequence, 1).add(item);

    Map<String, Object> m = AttributesJson.toSimpleMap(a);
    assertThat(m).containsEntry("PatientName", "张三")
        .containsEntry("ImageType", List.of("ORIGINAL", "PRIMARY"))
        .containsEntry("AccessionNumber", "")
        .containsEntry("(0009,1001)", "x")
        .containsEntry("(0009,0010)", "ACME");
    assertThat(m.get("ScheduledProcedureStepSequence"))
        .isEqualTo(List.of(Map.of("Modality", "CT")));
  }
}
