package io.dcmknife.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestRetrieveScp;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RetrieveApiTest {
  private final ObjectMapper json = new ObjectMapper();
  private final HttpClient http = HttpClient.newHttpClient();
  private StorageScp storage;
  private TestRetrieveScp pacs;
  private String session;
  private UiServer server;
  private NodeStore nodes;
  @TempDir Path home;

  @BeforeEach
  void start() {
    var paths = AppPaths.resolve(home, null);
    storage = new StorageScp(new StorageScpOptions("DEST", "127.0.0.1", 0, home.resolve("received"),
        null, null, null, null), e -> {}, null);
    storage.start();
    var dest = new Node("receiver", "DEST", "127.0.0.1", storage.port(), true, null, null);
    Path ct = TestDicom.ct().patient("TEST^ONLY", "P1").study("1.2.3").series("1.2.3.4")
        .sop("1.2.3.4.5").write(home.resolve("source.dcm"));
    pacs = TestRetrieveScp.start("QR", List.of(ct), Map.of("DEST", dest)).withService(new QueryApiTest.Peer());
    nodes = new NodeStore(paths);
    nodes.add(dest, false);
    nodes.add(new Node("source", "QR", "127.0.0.1", pacs.port(), true, null, null), false);
    server = UiServer.start(paths, 0);
  }

  @AfterEach
  void close() {
    http.close();
    server.close();
    pacs.close();
    storage.stop();
  }

  private JsonNode call(String path, Object body, int expected) throws Exception {
    var req = HttpRequest.newBuilder(URI.create(server.url() + "/api/" + path)).timeout(Duration.ofSeconds(10))
        .header("X-Dcmknife-Request", "1");
    if (session != null) req.header("Authorization", "Bearer " + session);
    if (body != null) req.POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
    var response = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
    if (expected == 401 || expected == 403) {
      assertThat(response.body()).isNotBlank();
      return json.getNodeFactory().textNode(response.body());
    }
    return json.readTree(response.body());
  }

  private String find(String model, String level, Map<String, String> keys) throws Exception {
    var found = call("query/find", Map.of("node", "source", "model", model, "level", level, "keys", keys), 200);
    assertThat(found.path("queryId").asText()).as(found.toString()).isNotEmpty();
    return found.path("queryId").asText();
  }

  private JsonNode move(String id, List<Integer> rows, String dest, List<String> confirmations, int status)
      throws Exception {
    var task = call("query/move", Map.of("queryId", id, "rows", rows, "destinationAet", dest,
        "confirmations", confirmations), status);
    return await(task);
  }

  private JsonNode await(JsonNode task) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
    while ("RUNNING".equals(task.path("state").asText()) && System.nanoTime() < deadline) {
      Thread.sleep(50);
      task = call("tasks/" + task.path("id").asText(), null, 200);
    }
    return task;
  }

  @Test
  void getPatientHierarchyReceivesAndDetectsDuplicates() throws Exception {
    String out = call("query/get-defaults", null, 200).path("outputDir").asText();
    assertThat(Path.of(out)).isEqualTo(home.resolve("data/retrieved"));
    var keys = new java.util.LinkedHashMap<String, String>();
    for (String level : List.of("PATIENT", "STUDY", "SERIES", "IMAGE")) {
      String id = find("patient-root", level, keys);
      var task = await(call("query/get", Map.of("queryId", id, "rows", List.of(0), "outputDir", out), 202));
      assertThat(task.path("state").asText()).as(task.toString()).isEqualTo("SUCCEEDED");
      assertThat(task.path("done").asInt()).isOne();
      assertThat(task.at("/result/0/received").asInt()).isOne();
      assertThat(task.at("/result/0/duplicates").asInt()).isEqualTo(level.equals("PATIENT") ? 0 : 1);
      assertThat(task.at("/result/0/response/report/presentationContexts/0/abstractSyntax").asText())
          .isEqualTo(UID.PatientRootQueryRetrieveInformationModelGet);
      assertThat(task.at("/recent/0/sopInstanceUid").asText()).isEqualTo("1.2.3.4.5");
      assertThat(task.at("/recent/0/transferSyntaxUid").asText()).isNotEmpty();
      Path file = Path.of(task.at("/recent/0/path").asText());
      assertThat(file).startsWith(Path.of(out));
      assertThat(TestDicom.read(file).getString(Tag.SOPInstanceUID)).isEqualTo("1.2.3.4.5");
      assertThat(pacs.getKeys().getLast().getString(Tag.QueryRetrieveLevel)).isEqualTo(level);
      switch (level) {
        case "PATIENT" -> keys.put("PatientID", "P1");
        case "STUDY" -> keys.put("StudyInstanceUID", "1.2.3");
        case "SERIES" -> keys.put("SeriesInstanceUID", "1.2.3.4");
        default -> assertThat(pacs.getKeys().getLast().getString(Tag.SOPInstanceUID)).isEqualTo("1.2.3.4.5");
      }
    }
    assertThat(pacs.moveKeys()).isEmpty();
  }

  @Test
  void remoteGetEnforcesScopeAndOffersAdditionalSopClasses() throws Exception {
    server.close();
    String token = java.util.UUID.randomUUID().toString();
    // 远程共享目录按真实路径比较，避免 Windows 8.3 短路径（如 ADMINI~1）造成误判
    Path root = home.toRealPath().resolve("shared");
    server = UiServer.start(AppPaths.resolve(home, null), 0, "0.0.0.0", token, root);
    call("query/get", Map.of(), 401);
    session = call("session/login", Map.of("token", token), 200).path("session").asText();
    String id = find("study-root", "STUDY", Map.of());
    String out = call("query/get-defaults", null, 200).path("outputDir").asText();
    assertThat(Path.of(out)).isEqualTo(root.resolve("retrieved"));
    call("query/get", Map.of("queryId", id, "rows", List.of(0), "outputDir", home.toString()), 403);
    call("query/get", Map.of("queryId", id, "rows", List.of(0), "outputDir", out,
        "extraSopClasses", List.of("bad")), 400);
    call("query/get", Map.of("queryId", id, "rows", List.of(0, 0), "outputDir", out), 400);
    assertThat(pacs.getKeys()).isEmpty();
    String extra = "1.2.826.0.1.3680043.10.1234.999.1";
    var task = await(call("query/get", Map.of("queryId", id, "rows", List.of(0), "outputDir", out,
        "extraSopClasses", List.of(extra)), 202));
    assertThat(task.path("state").asText()).as(task.toString()).isEqualTo("SUCCEEDED");
    var pcs = task.at("/result/0/response/report/presentationContexts");
    assertThat(pcs.get(0).path("abstractSyntax").asText()).isEqualTo(UID.StudyRootQueryRetrieveInformationModelGet);
    assertThat(pcs.toString()).contains(extra);
    assertThat(Path.of(task.at("/recent/0/path").asText())).startsWith(root);
  }

  @Test
  void confirmsBothNodesAndDeliversSelectedInstance() throws Exception {
    String id = find("patient-root", "IMAGE", Map.of("PatientID", "P1", "StudyInstanceUID", "1.2.3",
        "SeriesInstanceUID", "1.2.3.4"));
    move(id, List.of(0), "DEST", List.of(), 409);
    move(id, List.of(0), "DEST", List.of("source"), 409);
    move(id, List.of(0), "DEST", List.of("receiver"), 409);
    assertThat(pacs.moveKeys()).isEmpty();
    var task = move(id, List.of(0), "DEST", List.of("source", "receiver"), 202);
    assertThat(task.path("state").asText()).as(task.toString()).isEqualTo("SUCCEEDED");
    assertThat(task.at("/result/0/response/completed").asInt()).isEqualTo(1);
    assertThat(task.at("/result/0/response/report/presentationContexts/0/abstractSyntax").asText())
        .isEqualTo(UID.PatientRootQueryRetrieveInformationModelMove);
    var keys = pacs.moveKeys().getFirst();
    assertThat(keys.getString(Tag.PatientID)).isEqualTo("P1");
    assertThat(keys.getString(Tag.StudyInstanceUID)).isEqualTo("1.2.3");
    assertThat(keys.getString(Tag.SeriesInstanceUID)).isEqualTo("1.2.3.4");
    assertThat(keys.getString(Tag.SOPInstanceUID)).isEqualTo("1.2.3.4.5");
    try (var files = Files.walk(home.resolve("received"))) {
      var received = files.filter(Files::isRegularFile).toList();
      assertThat(received).hasSize(1);
      assertThat(TestDicom.read(received.getFirst()).getString(Tag.SOPInstanceUID)).isEqualTo("1.2.3.4.5");
    }
  }

  @Test
  void patientStudyAndSeriesUseOnlyUniqueKeys() throws Exception {
    var names = List.of("source", "receiver");
    String patient = find("patient-root", "PATIENT", Map.of("PatientID", "P*"));
    assertThat(move(patient, List.of(0), "DEST", names, 202).path("state").asText()).isEqualTo("SUCCEEDED");
    String study = find("study-root", "STUDY", Map.of("StudyDate", "20261201-20261212"));
    var batch = move(study, List.of(0, 1), "DEST", names, 202);
    assertThat(batch.path("done").asInt()).isEqualTo(2);
    assertThat(batch.path("result").size()).isEqualTo(2);
    String series = find("study-root", "SERIES", Map.of("StudyInstanceUID", "1.2.3"));
    assertThat(move(series, List.of(0), "DEST", names, 202).path("state").asText()).isEqualTo("SUCCEEDED");
    var keys = pacs.moveKeys();
    assertThat(keys).extracting(k -> k.getString(Tag.QueryRetrieveLevel))
        .containsExactly("PATIENT", "STUDY", "STUDY", "SERIES");
    assertThat(keys.getFirst().getString(Tag.PatientID)).isEqualTo("P1");
    assertThat(keys.getFirst().contains(Tag.StudyInstanceUID)).isFalse();
    assertThat(keys.get(1).contains(Tag.StudyDate)).isFalse();
    assertThat(keys.get(2).getString(Tag.StudyInstanceUID)).isEqualTo("1.2.4");
    assertThat(keys.getLast().getString(Tag.SeriesInstanceUID)).isEqualTo("1.2.3.4");
    assertThat(keys.getLast().contains(Tag.SOPInstanceUID)).isFalse();
  }

  @Test
  void unknownDestinationStopsBatchAndKeepsStatus() throws Exception {
    String id = find("study-root", "STUDY", Map.of());
    var task = move(id, List.of(20, 0), "UNKNOWN", List.of("source"), 202);
    assertThat(task.path("state").asText()).isEqualTo("FAILED");
    assertThat(task.at("/result/0/response/finalStatus/hex").asText()).isEqualTo("0xA801");
    assertThat(pacs.moveKeys()).hasSize(1);
    assertThat(pacs.moveKeys().getFirst().getString(Tag.StudyInstanceUID)).isEqualTo("1.2.23");
    assertThat(pacs.moveKeys().getFirst().contains(Tag.PatientID)).isFalse();
  }

  @Test
  void missingStorageContextReturnsA702() throws Exception {
    checkPartialFailure(false, "0xA702");
  }

  @Test
  void unreadableInstanceReturnsB000() throws Exception {
    checkPartialFailure(true, "0xB000");
  }

  private void checkPartialFailure(boolean unreadable, String status) throws Exception {
    pacs.close();
    Path unsupported = TestDicom.ct().sop("1.2.8.9")
        .set(Tag.SOPClassUID, org.dcm4che3.data.VR.UI, unreadable ? UID.CTImageStorage : "1.2.826.0.1.3680043.10.1234.999.1")
        .write(home.resolve("private.dcm"));
    pacs = TestRetrieveScp.start("QR", List.of(home.resolve("source.dcm"), unsupported), Map.of())
        .withService(new QueryApiTest.Peer());
    nodes.update(new Node("source", "QR", "127.0.0.1", pacs.port(), true, null, null));
    if (unreadable) pacs.unreadableInstance("1.2.8.9");
    String id = find("study-root", "STUDY", Map.of());
    var task = await(call("query/get", Map.of("queryId", id, "rows", List.of(0),
        "outputDir", home.resolve("partial").toString()), 202));
    assertThat(task.path("state").asText()).isEqualTo("FAILED");
    assertThat(task.at("/transfer/received").asInt()).isOne();
    assertThat(task.at("/transfer/failedInstances").asInt()).isOne();
    assertThat(task.at("/transfer/retryRows").toString()).isEqualTo("[0]");
    assertThat(task.at("/result/0/response/failedSopInstanceUids/0").asText()).isEqualTo("1.2.8.9");
    assertThat(task.at("/result/0/response/finalStatus/hex").asText()).isEqualTo(status);
    assertThat(Path.of(task.at("/recent/0/path").asText())).isRegularFile();
  }

  @Test
  void cancelsGetAndRetriesOnlyCancelledAndUnstartedRows() throws Exception {
    cancelAndRetry(false);
  }

  @Test
  void cancelsMoveAndRequiresFreshProductionConfirmation() throws Exception {
    cancelAndRetry(true);
  }

  private void cancelAndRetry(boolean move) throws Exception {
    pacs.close();
    var files = java.util.stream.IntStream.range(0, 4).mapToObj(i -> TestDicom.ct()
        .study("1.2.3").series("1.2.3.4").sop("1.2.3.4." + i).write(home.resolve(i + ".dcm"))).toList();
    var dest = nodes.find("receiver").orElseThrow();
    pacs = TestRetrieveScp.start("QR", files, Map.of("DEST", dest))
        .withService(new QueryApiTest.Peer()).pauseUntilCancel(2);
    nodes.update(new Node("source", "QR", "127.0.0.1", pacs.port(), true, null, null));
    String query = find("study-root", "STUDY", Map.of());
    var rows = List.of(0, 1, 2);
    var confirmations = List.of("source", "receiver");
    String route = move ? "query/move" : "query/get";
    var body = move ? Map.of("queryId", query, "rows", rows, "destinationAet", "DEST",
        "confirmations", confirmations) : Map.of("queryId", query, "rows", rows, "outputDir", home.resolve("out").toString());
    var task = call(route, body, 202);
    String id = task.path("id").asText();
    String path = "tasks/" + id;
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      task = call(path, null, 200);
      if (task.at("/transfer/row").asInt(-1) == 1 && task.at("/transfer/pending/remaining").asInt() > 0
          && (move || task.at("/transfer/received").asInt() >= 5)) break;
      Thread.sleep(30);
    }
    assertThat(task.at("/transfer/pending/remaining").asInt()).isPositive();
    assertThat(task.path("done").asInt()).isOne();
    call(route, body, 409);
    call(path + "/stop", Map.of(), 200);
    var done = await(call(path + "/stop", Map.of(), 200));
    assertThat(pacs.cancellations()).isOne();
    assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("STOPPED");
    assertThat(done.at("/result/1/response/finalStatus/hex").asText()).isEqualTo("0xFE00");
    assertThat(done.at("/transfer/retryRows").toString()).isEqualTo("[1,2]");
    assertThat(done.at("/transfer/unstarted").toString()).isEqualTo("[2]");
    if (!move) {
      assertThat(done.at("/transfer/duplicates").asInt()).isPositive();
      assertThat(Path.of(done.at("/recent/0/path").asText())).isRegularFile();
    } else {
      call("query/retry", Map.of("taskId", id), 409);
    }
    var retry = Map.of("taskId", id, "confirmations", confirmations);
    var next = await(call("query/retry", retry, 202));
    assertThat(next.path("state").asText()).isEqualTo("SUCCEEDED");
    assertThat(next.path("done").asInt()).isEqualTo(2);
    assertThat(move ? pacs.moveKeys() : pacs.getKeys()).extracting(a -> a.getString(Tag.StudyInstanceUID))
        .containsExactly("1.2.3", "1.2.4", "1.2.4", "1.2.5");
    call("query/retry", retry, 400);
    call("query/retry", Map.of("taskId", next.path("id").asText()), 400);
  }

  @Test
  void rejectsInvalidBatchOrChangedSourceBeforeSending() throws Exception {
    String id = find("patient-root", "PATIENT", Map.of("PatientName", "TEST*"));
    var names = List.of("source", "receiver");
    move("missing", List.of(0), "DEST", names, 400);
    move(id, List.of(0, 1), "DEST", names, 400);
    move(id, List.of(0, 0), "DEST", names, 400);
    move(id, List.of(0), " ", names, 400);
    nodes.update(new Node("source", "OTHER", "127.0.0.1", pacs.port(), false, null, null));
    move(id, List.of(0), "DEST", names, 400);
    assertThat(pacs.moveKeys()).isEmpty();
  }
}
