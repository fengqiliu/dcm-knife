package io.dcmknife.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.testing.TestScp;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QueryApiTest {
  private final ObjectMapper json = new ObjectMapper();
  private final Peer peer = new Peer();
  private final HttpClient http = HttpClient.newHttpClient();
  private TestScp scp;
  private UiServer server;

  @BeforeEach
  void start(@TempDir Path home) {
    scp = TestScp.start("QR").withService(peer);
    var paths = AppPaths.resolve(home, null);
    new NodeStore(paths).add(new Node("qa", "QR", "127.0.0.1", scp.port(), false, null, null), false);
    server = UiServer.start(paths, 0);
  }

  @AfterEach
  void close() {
    http.close();
    server.close();
    scp.close();
  }

  private JsonNode find(String model, String level, Map<String, String> keys, int max, int status) throws Exception {
    var body = Map.of("node", "qa", "model", model, "level", level, "keys", keys, "maxResults", max);
    var request = HttpRequest.newBuilder(URI.create(server.url() + "/api/query/find"))
        .timeout(Duration.ofSeconds(10)).header("X-Dcmknife-Request", "1")
        .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
    var response = http.send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    return json.readTree(response.body());
  }

  @Test
  void patientRootCarriesAllAncestorKeys() throws Exception {
    String model = "patient-root";
    var patient = find(model, "PATIENT", Map.of("PatientName", "张*"), 100, 200);
    assertThat(peer.received.getFirst().getString(Tag.PatientName)).isEqualTo("张*");
    String id = patient.at("/matches/0/PatientID").asText();
    var study = find(model, "STUDY", Map.of("PatientID", id), 100, 200);
    String studyId = study.at("/matches/0/StudyInstanceUID").asText();
    var series = find(model, "SERIES", Map.of("PatientID", id, "StudyInstanceUID", studyId), 100, 200);
    var image = find(model, "IMAGE", Map.of("PatientID", id, "StudyInstanceUID", studyId,
        "SeriesInstanceUID", series.at("/matches/0/SeriesInstanceUID").asText()), 100, 200);
    assertThat(image.at("/matches/0/SOPInstanceUID").asText()).isEqualTo("1.2.3.4.5");
    assertThat(image.path("sopClassUid").asText()).isEqualTo(UID.PatientRootQueryRetrieveInformationModelFind);
    assertThat(peer.received).extracting(a -> a.getString(Tag.QueryRetrieveLevel))
        .containsExactly("PATIENT", "STUDY", "SERIES", "IMAGE");
    var last = peer.received.getLast();
    assertThat(last.getString(Tag.PatientID)).isEqualTo("P1");
    assertThat(last.getString(Tag.StudyInstanceUID)).isEqualTo("1.2.3");
    assertThat(last.getString(Tag.SeriesInstanceUID)).isEqualTo("1.2.3.4");
    assertThat(image.at("/report/remote/aet").asText()).isEqualTo("QR");
  }

  @Test
  void studyRootReportsLimitEmptyAndFailure() throws Exception {
    var limited = find("study-root", "STUDY", Map.of("StudyDate", "20261201-20261212"), 2, 200);
    assertThat(limited.path("sopClassUid").asText()).isEqualTo(UID.StudyRootQueryRetrieveInformationModelFind);
    assertThat(limited.path("matches").size()).isEqualTo(2);
    assertThat(limited.path("truncated").asBoolean()).isTrue();
    assertThat(peer.received.getFirst().getString(Tag.StudyDate)).isEqualTo("20261201-20261212");
    var empty = find("study-root", "STUDY", Map.of("PatientID", "EMPTY"), 20, 200);
    assertThat(empty.path("count").asInt()).isZero();
    assertThat(empty.at("/finalStatus/hex").asText()).isEqualTo("0x0000");
    var failed = find("study-root", "STUDY", Map.of("PatientID", "FAIL"), 20, 200);
    assertThat(failed.at("/error/code").asText()).isEqualTo("DIMSE_FAILURE");
    assertThat(failed.at("/finalStatus/hex").asText()).isEqualTo("0xA700");
  }

  @Test
  void rejectsInvalidOrUnscopedRequestsBeforeAssociation() throws Exception {
    find("study-root", "PATIENT", Map.of(), 20, 400);
    find("patient-root", "STUDY", Map.of("PatientID", "*"), 20, 400);
    find("study-root", "IMAGE", Map.of("StudyInstanceUID", "1.2"), 20, 400);
    find("study-root", "SERIES", Map.of("StudyInstanceUID", "bad"), 20, 400);
    find("study-root", "STUDY", Map.of("QueryRetrieveLevel", "IMAGE"), 20, 400);
    find("study-root", "STUDY", Map.of(), 1001, 400);
    assertThat(peer.received).isEmpty();
  }

  static final class Peer extends BasicCFindSCP {
    final List<Attributes> received = new CopyOnWriteArrayList<>();

    Peer() {
      super(UID.PatientRootQueryRetrieveInformationModelFind, UID.StudyRootQueryRetrieveInformationModelFind);
    }

    @Override
    protected QueryTask calculateMatches(Association as, PresentationContext pc, Attributes rq, Attributes keys)
        throws DicomServiceException {
      received.add(new Attributes(keys));
      String patient = keys.getString(Tag.PatientID);
      if ("FAIL".equals(patient)) throw new DicomServiceException(0xA700);
      String level = keys.getString(Tag.QueryRetrieveLevel);
      int count = "EMPTY".equals(patient) ? 0 : "STUDY".equals(level) ? 21 : 1;
      return new BasicQueryTask(as, pc, rq, keys) {
        int index;

        @Override
        protected boolean hasMoreMatches() {
          return index < count;
        }

        @Override
        protected Attributes nextMatch() {
          var row = new Attributes();
          row.setString(Tag.PatientID, VR.LO, "P1");
          row.setString(Tag.PatientName, VR.PN, "TEST^ONLY");
          String study = keys.getString(Tag.StudyInstanceUID, "1.2." + (3 + index++));
          row.setString(Tag.StudyInstanceUID, VR.UI, study);
          row.setString(Tag.SeriesInstanceUID, VR.UI, study + ".4");
          row.setString(Tag.SOPInstanceUID, VR.UI, study + ".4.5");
          return row;
        }
      };
    }
  }
}
