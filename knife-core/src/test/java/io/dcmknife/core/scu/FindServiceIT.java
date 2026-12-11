package io.dcmknife.core.scu;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.config.Node;
import io.dcmknife.core.diag.StatusInfo.Category;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.mwl.MwlScp;
import io.dcmknife.core.mwl.MwlScpOptions;
import io.dcmknife.core.mwl.WorklistSource;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.testing.TestScp;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCFindSCP;
import org.dcm4che3.net.service.BasicQueryTask;
import org.dcm4che3.net.service.DicomServiceException;
import org.dcm4che3.net.service.QueryTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FindServiceIT {
  @TempDir Path t;

  private static ScuConnector connector() {
    return new ScuConnector("DCMKNIFE", Timeouts.defaults(), false, null);
  }

  private static Map<TagPath, String> keys(String... kv) {
    Map<TagPath, String> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put(TagPath.parse(kv[i]), kv[i + 1]);
    }
    return m;
  }

  private static FindRequest req(int port, String aet, Level level, Map<TagPath, String> keys, int max) {
    return new FindRequest(new Node(null, aet, "127.0.0.1", port, false, null, null), level, keys, List.of(),
        null, max);
  }

  /** 记录收到的请求，返回 count 条结果，或者直接返回失败状态。 */
  static final class RecordingFind extends BasicCFindSCP {
    final List<Attributes> requests = new CopyOnWriteArrayList<>();
    final List<String> sopClasses = new CopyOnWriteArrayList<>();
    final int count;
    final Integer failStatus;

    RecordingFind(int count, Integer failStatus) {
      super(UID.StudyRootQueryRetrieveInformationModelFind, UID.PatientRootQueryRetrieveInformationModelFind);
      this.count = count;
      this.failStatus = failStatus;
    }

    @Override
    protected QueryTask calculateMatches(Association as, PresentationContext pc, Attributes rq, Attributes keys)
        throws DicomServiceException {
      requests.add(new Attributes(keys));
      sopClasses.add(rq.getString(Tag.AffectedSOPClassUID));
      if (failStatus != null) {
        throw new DicomServiceException(failStatus);
      }
      List<Attributes> results = new ArrayList<>();
      for (int i = 0; i < count; i++) {
        var a = new Attributes();
        a.setString(Tag.QueryRetrieveLevel, VR.CS, keys.getString(Tag.QueryRetrieveLevel));
        a.setString(Tag.StudyInstanceUID, VR.UI, "1.2.3." + i);
        a.setString(Tag.PatientID, VR.LO, "P" + i);
        results.add(a);
      }
      var it = results.iterator();
      return new BasicQueryTask(as, pc, rq, keys) {
        @Override
        protected boolean hasMoreMatches() {
          return it.hasNext();
        }

        @Override
        protected Attributes nextMatch() {
          return it.next();
        }
      };
    }
  }

  private MwlScp mwl(List<KnifeEvent> events) {
    Path data = t.resolve("worklist.json");
    WorklistSource.writeSample(data);
    var scp = new MwlScp(new MwlScpOptions("MWLSCP", "127.0.0.1", 0, data, Set.of()), events::add, null);
    scp.start();
    return scp;
  }

  @Test
  @SuppressWarnings("unchecked")
  void mwlByModalityShortcut() {
    var scp = mwl(new CopyOnWriteArrayList<>());
    try (var c = connector()) {
      var r = new FindService().find(c, req(scp.port(), "MWLSCP", Level.MWL, keys("Modality", "CT"), 1000));
      assertThat(r.error()).isNull();
      assertThat(r.sopClassUid()).isEqualTo(UID.ModalityWorklistInformationModelFind);
      assertThat(r.count()).isEqualTo(2);
      assertThat(r.finalStatus().category()).isEqualTo(Category.SUCCESS);
      var sps = (List<Map<String, Object>>) r.matches().get(0).get("ScheduledProcedureStepSequence");
      assertThat(sps.get(0)).containsEntry("Modality", "CT");
      assertThat(r.matches().get(0)).containsKeys("PatientName", "AccessionNumber");
    } finally {
      scp.stop();
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void mwlChineseNameKey() {
    List<KnifeEvent> events = new CopyOnWriteArrayList<>();
    var scp = mwl(events);
    try (var c = connector()) {
      var r = new FindService().find(c, req(scp.port(), "MWLSCP", Level.MWL, keys("PatientName", "张*"), 1000));
      assertThat(r.count()).isEqualTo(1);
      assertThat(r.matches().get(0)).containsEntry("PatientName", "张三");
      var query = events.stream().filter(e -> e.event().equals("mwl_query")).findFirst().orElseThrow();
      assertThat((Map<String, Object>) query.data().get("keys")).containsEntry("SpecificCharacterSet", "ISO_IR 192");
    } finally {
      scp.stop();
    }
  }

  @Test
  void studyLevelSetsQrLevel() {
    var find = new RecordingFind(1, null);
    try (var scp = TestScp.start("QRSCP").withService(find); var c = connector()) {
      var r = new FindService().find(c, req(scp.port(), "QRSCP", Level.STUDY, keys("PatientID", "P1"), 1000));
      assertThat(r.count()).isEqualTo(1);
      assertThat(find.requests.get(0).getString(Tag.QueryRetrieveLevel)).isEqualTo("STUDY");
      assertThat(find.requests.get(0).getString(Tag.PatientID)).isEqualTo("P1");
      assertThat(find.requests.get(0).contains(Tag.StudyInstanceUID)).isTrue(); // 默认返回键
      assertThat(find.requests.get(0).contains(Tag.SpecificCharacterSet)).isFalse();
      assertThat(find.sopClasses.get(0)).isEqualTo(UID.StudyRootQueryRetrieveInformationModelFind);
    }
  }

  @Test
  void patientLevelUsesPatientRoot() {
    var find = new RecordingFind(1, null);
    try (var scp = TestScp.start("QRSCP").withService(find); var c = connector()) {
      new FindService().find(c, req(scp.port(), "QRSCP", Level.PATIENT, keys(), 1000));
      assertThat(find.sopClasses.get(0)).isEqualTo(UID.PatientRootQueryRetrieveInformationModelFind);
      assertThat(find.requests.get(0).getString(Tag.QueryRetrieveLevel)).isEqualTo("PATIENT");
    }
  }

  @Test
  void maxResultsTruncatesAndCancels() {
    var find = new RecordingFind(50, null);
    try (var scp = TestScp.start("QRSCP").withService(find); var c = connector()) {
      var r = new FindService().find(c, req(scp.port(), "QRSCP", Level.STUDY, keys(), 10));
      assertThat(r.count()).isEqualTo(10);
      assertThat(r.matches()).hasSize(10);
      assertThat(r.truncated()).isTrue();
    }
  }

  @Test
  void failureStatusExplained() {
    var find = new RecordingFind(0, 0xC000);
    try (var scp = TestScp.start("QRSCP").withService(find); var c = connector()) {
      var r = new FindService().find(c, req(scp.port(), "QRSCP", Level.STUDY, keys(), 1000));
      assertThat(r.finalStatus().category()).isEqualTo(Category.FAILURE);
      assertThat(r.finalStatus().hex()).isEqualTo("0xC000");
      assertThat(r.error().code()).isEqualTo("DIMSE_FAILURE");
    }
  }

  @Test
  void connectionFailureHasErrorAndReport() {
    try (var c = connector()) {
      var r = new FindService().find(c, req(TestScp.freePort(), "QRSCP", Level.STUDY, keys(), 1000));
      assertThat(r.error().code()).isEqualTo("CONNECTION_REFUSED");
      assertThat(r.report()).isNotNull();
      assertThat(r.finalStatus()).isNull();
    }
  }
}
