package io.dcmknife.core.mwl;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.testing.TestFinder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MwlScpIT {
  static final String DATA = """
      [
        {"patientName":"张三","patientId":"P1","accessionNumber":"A1","modality":"CT","scheduledStartDate":"20261205","scheduledStationAet":"CT01"},
        {"patientName":"李四","patientId":"P2","accessionNumber":"A2","modality":"CT","scheduledStartDate":"20261215"},
        {"patientName":"WANG^WU","patientId":"P3","accessionNumber":"A3","modality":"MR","scheduledStartDate":"20270105"}
      ]""";

  @TempDir Path t;
  private Path data;
  private MwlScp scp;
  private final List<KnifeEvent> events = new CopyOnWriteArrayList<>();

  @BeforeEach
  void start() throws Exception {
    data = Files.writeString(t.resolve("worklist.json"), DATA);
    scp = new MwlScp(new MwlScpOptions("MWLSCP", "127.0.0.1", 0, data, Set.of()), events::add, null);
    scp.start();
  }

  @AfterEach
  void stop() {
    scp.stop();
  }

  private List<Attributes> query(Attributes keys) throws Exception {
    return TestFinder.find(scp.port(), "MWLSCP", UID.ModalityWorklistInformationModelFind, keys);
  }

  private static Attributes keys(String modality, String date) {
    var keys = new Attributes();
    keys.setNull(Tag.PatientName, VR.PN);
    keys.setNull(Tag.PatientID, VR.LO);
    keys.setNull(Tag.AccessionNumber, VR.SH);
    var sps = new Attributes();
    if (modality == null) {
      sps.setNull(Tag.Modality, VR.CS);
    } else {
      sps.setString(Tag.Modality, VR.CS, modality);
    }
    if (date == null) {
      sps.setNull(Tag.ScheduledProcedureStepStartDate, VR.DA);
    } else {
      sps.setString(Tag.ScheduledProcedureStepStartDate, VR.DA, date);
    }
    keys.newSequence(Tag.ScheduledProcedureStepSequence, 1).add(sps);
    return keys;
  }

  @Test
  void modalityInSpsMatches() throws Exception {
    var r = query(keys("CT", null));
    assertThat(r).extracting(a -> a.getString(Tag.PatientID)).containsExactlyInAnyOrder("P1", "P2");
    assertThat(events).filteredOn(e -> e.event().equals("mwl_query")).singleElement()
        .satisfies(e -> assertThat(e.data()).containsEntry("callingAet", "FINDSCU").containsEntry("matches", 2));
  }

  @Test
  void wildcardName() throws Exception {
    var keys = keys(null, null);
    keys.setString(Tag.PatientName, VR.PN, "张*");
    keys.setString(Tag.SpecificCharacterSet, VR.CS, "ISO_IR 192");
    assertThat(query(keys)).extracting(a -> a.getString(Tag.PatientID)).containsExactly("P1");
    var lower = keys(null, null);
    lower.setString(Tag.PatientName, VR.PN, "wang*");
    assertThat(query(lower)).extracting(a -> a.getString(Tag.PatientID)).containsExactly("P3");
  }

  @Test
  void dateRange() throws Exception {
    assertThat(query(keys(null, "20261201-20261231"))).extracting(a -> a.getString(Tag.PatientID))
        .containsExactlyInAnyOrder("P1", "P2");
    assertThat(query(keys(null, "20261210-"))).extracting(a -> a.getString(Tag.PatientID))
        .containsExactlyInAnyOrder("P2", "P3");
  }

  @Test
  void universalReturnsAll() throws Exception {
    assertThat(query(new Attributes())).hasSize(3);
  }

  @Test
  void responseOnlyRequestedKeysAndCharset() throws Exception {
    var keys = new Attributes();
    keys.setNull(Tag.PatientName, VR.PN);
    var sps = new Attributes();
    sps.setString(Tag.Modality, VR.CS, "CT");
    keys.newSequence(Tag.ScheduledProcedureStepSequence, 1).add(sps);
    var r = query(keys);
    assertThat(r).hasSize(2).allSatisfy(a -> {
      assertThat(a.contains(Tag.AccessionNumber)).isFalse();
      assertThat(a.getString(Tag.SpecificCharacterSet)).isEqualTo("ISO_IR 192");
    });
    assertThat(r).extracting(a -> a.getString(Tag.PatientName)).contains("张三");
  }

  @Test
  void reloadsWhenFileChanges() throws Exception {
    assertThat(query(new Attributes())).hasSize(3);
    Files.writeString(data, DATA.replace("]", ",{\"patientId\":\"P4\",\"modality\":\"DX\"}]"));
    Files.setLastModifiedTime(data, FileTime.fromMillis(Files.getLastModifiedTime(data).toMillis() + 2000));
    assertThat(query(new Attributes())).hasSize(4);
  }
}
