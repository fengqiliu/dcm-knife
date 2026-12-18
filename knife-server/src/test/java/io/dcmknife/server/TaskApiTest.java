package io.dcmknife.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.mwl.MwlScp;
import io.dcmknife.core.mwl.MwlScpOptions;
import io.dcmknife.core.mwl.WorklistSource;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.core.stgcmt.CommitOptions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestFinder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskApiTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @TempDir Path home;
  @TempDir Path data;

  private UiServer server;
  private HttpClient http;
  private StorageScp scp;
  private NodeStore nodes;

  @BeforeEach
  void start() {
    AppPaths paths = AppPaths.resolve(home, null);
    server = UiServer.start(paths, 0);
    http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    scp = new StorageScp(new StorageScpOptions("RECV", "127.0.0.1", 0, data.resolve("recv"), Set.of(), Set.of(),
        Set.of(), null), e -> { }, null);
    scp.start();
    nodes = new NodeStore(paths);
    nodes.add(new Node("测试PACS", "RECV", "127.0.0.1", scp.port(), false, null, null), false);
    nodes.add(new Node("生产PACS", "RECV", "127.0.0.1", scp.port(), true, null, null), false);
  }

  @AfterEach
  void stop() {
    http.close();
    if (server != null) {
      server.close();
    }
    scp.stop();
  }

  @Test
  void storeSendsFilesAndReportsResult() throws Exception {
    Path dir = cts("in", 3);

    var started = post("/api/tasks/store", Map.of("node", "测试PACS", "inputs", List.of(dir.toString())));

    assertThat(started.statusCode()).as(started.body()).isEqualTo(202);
    JsonNode done = await(json(started).path("id").asText());
    assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("SUCCEEDED");
    assertThat(done.path("kind").asText()).isEqualTo("store");
    assertThat(done.at("/result/succeeded").asInt()).isEqualTo(3);
    assertThat(done.path("recent").size()).isEqualTo(3);
    assertThat(done.path("associations").size()).isGreaterThanOrEqualTo(1);
    assertThat(received()).isEqualTo(3);
  }

  @Test
  void commitReportsOnlyArchivedInstancesAndPreservesFailureDetails() throws Exception {
    Path dir = cts("commit", 2);
    String first = dir.resolve("000.dcm").toString();
    var one = Map.of("node", "生产PACS", "inputs", List.of(first), "confirmProduction", "生产PACS");
    assertThat(await(json(post("/api/tasks/store", one)).path("id").asText()).path("state").asText())
        .isEqualTo("SUCCEEDED");
    var response = post("/api/tasks/commit", one);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
    var ok = await(json(response).path("id").asText());
    assertThat(ok.path("kind").asText()).isEqualTo("commit");
    assertThat(ok.path("state").asText()).as(ok.toString()).isEqualTo("SUCCEEDED");
    assertThat(ok.at("/result/report/succeeded").asInt()).isOne();
    assertThat(ok.at("/result/actionStatus").asText()).isEqualTo("0x0000");
    assertThat(ok.at("/result/transactionUid").asText()).isNotBlank();
    assertThat(ok.at("/associations/0/outcome").asText()).isEqualTo("ESTABLISHED");
    var mixed = post("/api/tasks/commit", Map.of("node", "测试PACS", "inputs", List.of(dir.toString(), first),
        "confirmProduction", "生产PACS", "reportTimeout", 10));
    var done = await(json(mixed).path("id").asText());
    assertThat(done.path("state").asText()).isEqualTo("FAILED");
    assertThat(done.at("/error/code").asText()).isEqualTo("COMMIT_FAILED");
    assertThat(done.at("/result/duplicates").asInt()).isOne();
    assertThat(done.at("/result/report/failures/0/reason").asInt()).isEqualTo(0x0112);
    assertThat(done.path("total").asInt()).isEqualTo(2);
    assertThat(done.path("done").asInt()).isEqualTo(2);
    assertThat(done.path("failed").asInt()).isOne();
    assertThat(received()).isOne();
  }

  @Test
  void commitChecksAliasConfirmationTimeoutAndInputsBeforeScheduling() throws Exception {
    String dir = cts("guard", 1).toString();
    var body = new HashMap<String, Object>();
    body.put("inputs", List.of(dir));
    for (String name : List.of("生产PACS", "测试PACS")) {
      body.put("node", name);
      var blocked = post("/api/tasks/commit", body);
      assertThat(blocked.statusCode()).isEqualTo(409);
      assertThat(json(blocked).path("code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
      assertThat(json(blocked).path("confirmationNode").asText()).isEqualTo("生产PACS");
    }
    body.put("confirmProduction", "测试PACS");
    assertThat(json(post("/api/tasks/commit", body)).path("code").asText())
        .isEqualTo("PRODUCTION_CONFIRMATION_MISMATCH");
    body.put("confirmProduction", "生产PACS");
    for (int timeout : List.of(0, 86401)) {
      body.put("reportTimeout", timeout);
      assertThat(post("/api/tasks/commit", body).statusCode()).isEqualTo(400);
    }
    body.remove("reportTimeout");
    body.put("inputs", List.of());
    assertThat(post("/api/tasks/commit", body).statusCode()).isEqualTo(400);
    body.put("inputs", List.of(data.resolve("missing").toString()));
    assertThat(post("/api/tasks/commit", body).statusCode()).isEqualTo(404);
    assertThat(json(get("/api/tasks")).size()).isZero();
  }

  @Test
  void mppsReportsExamAndChecksConfirmationBeforeScheduling() throws Exception {
    Path worklist = data.resolve("worklist.json");
    WorklistSource.writeSample(worklist);
    var ris = new MwlScp(new MwlScpOptions("RIS", "127.0.0.1", 0, worklist, Set.of(), true, data.resolve("mpps")),
        e -> { }, null);
    ris.start();
    try {
      nodes.add(new Node("测试RIS", "RIS", "127.0.0.1", ris.port(), false, null, null), false);
      nodes.add(new Node("生产RIS", "RIS", "127.0.0.1", ris.port(), true, null, null), false);
      String exam = data.resolve("exam").toString();
      String study = TestDicom.newUid();
      for (int i = 0; i < 2; i++) {
        TestDicom.ct().study(study).write(data.resolve("exam/" + i + ".dcm"));
      }

      var body = new HashMap<String, Object>(Map.of("node", "测试RIS", "inputs", List.of(exam)));
      var blocked = post("/api/tasks/mpps", body);
      assertThat(blocked.statusCode()).as(blocked.body()).isEqualTo(409);
      assertThat(json(blocked).path("confirmationNode").asText()).isEqualTo("生产RIS");
      body.put("status", "finished");
      assertThat(post("/api/tasks/mpps", body).statusCode()).isEqualTo(400);
      assertThat(json(get("/api/tasks")).size()).isZero();

      body.put("status", "DISCONTINUED");
      body.put("confirmProduction", "生产RIS");
      var started = post("/api/tasks/mpps", body);
      assertThat(started.statusCode()).as(started.body()).isEqualTo(202);
      var done = await(json(started).path("id").asText());
      assertThat(done.path("kind").asText()).isEqualTo("mpps");
      assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("SUCCEEDED");
      assertThat(done.at("/result/requestedStatus").asText()).isEqualTo("DISCONTINUED");
      assertThat(done.at("/result/instances").asInt()).isEqualTo(2);
      assertThat(done.at("/result/set/hex").asText()).isEqualTo("0x0000");
      assertThat(done.at("/associations/0/outcome").asText()).isEqualTo("ESTABLISHED");
      assertThat(data.resolve("mpps/" + done.at("/result/sopInstanceUid").asText() + ".dcm")).isRegularFile();

      var unsupported = post("/api/tasks/mpps", Map.of("node", "测试PACS", "inputs", List.of(exam),
          "confirmProduction", "生产PACS"));
      var failed = await(json(unsupported).path("id").asText());
      assertThat(failed.path("state").asText()).isEqualTo("FAILED");
      assertThat(failed.at("/error/code").asText()).isEqualTo("DIMSE_FAILURE");
      assertThat(failed.at("/result/create/category").asText()).isEqualTo("FAILURE");
      assertThat(failed.at("/result/set").isMissingNode()).isTrue();
    } finally {
      ris.stop();
    }
  }

  @Test
  void commitReceivesReportOnListenPort() throws Exception {
    int listen = io.dcmknife.testing.TestScp.freePort();
    var options = new CommitOptions(true, CommitOptions.ReplyMode.NEW, null, listen, null, null);
    var pacs = new StorageScp(new StorageScpOptions("NEWPACS", "127.0.0.1", 0, data.resolve("newrecv"), null, null,
        null, null, options), e -> { }, null);
    pacs.start();
    try {
      nodes.add(new Node("回连PACS", "NEWPACS", "127.0.0.1", pacs.port(), false, null, null), false);
      String file = cts("listen", 1).resolve("000.dcm").toString();
      var body = Map.of("node", "回连PACS", "inputs", List.of(file));
      assertThat(await(json(post("/api/tasks/store", body)).path("id").asText()).path("state").asText())
          .isEqualTo("SUCCEEDED");
      assertThat(post("/api/tasks/commit", Map.of("node", "回连PACS", "inputs", List.of(file), "listenPort", 70000))
          .statusCode()).isEqualTo(400);
      var done = await(json(post("/api/tasks/commit",
          Map.of("node", "回连PACS", "inputs", List.of(file), "listenPort", listen))).path("id").asText());
      assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("SUCCEEDED");
      assertThat(done.at("/result/reportVia").asText()).isEqualTo("new");
      assertThat(done.at("/result/listenPort").asInt()).isEqualTo(listen);
    } finally {
      pacs.stop();
    }
  }

  @Test
  void tlsNodeIsSavedAndEchoedWithCertificateDetails() throws Exception {
    Path certs = data.resolve("certs");
    Files.createDirectories(certs);
    Path serverP12 = io.dcmknife.testing.TestTls.keypair(certs, "server", "pacs-web");
    io.dcmknife.testing.TestTls.exportPem(serverP12, home.resolve("config/tls/ca/hospital.pem"));
    try (var scp = io.dcmknife.testing.TestScp.startTls("TLSPACS", serverP12, null)) {
      var node = Map.of("name", "加密PACS", "aet", "TLSPACS", "host", "127.0.0.1", "port", scp.port(),
          "production", false, "tls", Map.of("enabled", true, "insecure", false));
      assertThat(post("/api/nodes", node).statusCode()).isEqualTo(201);
      var saved = Stream.of(MAPPER.treeToValue(json(get("/api/nodes")), JsonNode[].class))
          .filter(n -> n.path("name").asText().equals("加密PACS")).findFirst().orElseThrow();
      assertThat(saved.at("/tls/enabled").asBoolean()).isTrue();
      var echo = json(post("/api/nodes/echo", Map.of("name", "加密PACS")));
      assertThat(echo.path("ok").asBoolean()).as(echo.toString()).isTrue();
      assertThat(echo.at("/report/tls/peerSubject").asText()).contains("CN=pacs-web");
    }
  }

  @Test
  void commitWaitingForReportCanBeStoppedOrTimeOut() throws Exception {
    var delayed = new CommitOptions(true, CommitOptions.ReplyMode.SAME, null, null, null, Duration.ofSeconds(3));
    var peer = new StorageScp(new StorageScpOptions("DELAY", "127.0.0.1", 0, data.resolve("delayed"),
        null, null, null, null, delayed), event -> {}, null);
    peer.start();
    try {
      nodes.add(new Node("slow", "DELAY", "127.0.0.1", peer.port(), false, null, null), false);
      var inputs = List.of(cts("slow", 1).toString());
      var started = post("/api/tasks/commit", Map.of("node", "slow", "inputs", inputs));
      assertThat(started.statusCode()).as(started.body()).isEqualTo(202);
      String id = json(started).path("id").asText();
      JsonNode waiting = json(started);
      for (int i = 0; i < 100 && !waiting.has("result"); i++) {
        Thread.sleep(30);
        waiting = json(get("/api/tasks/" + id));
      }
      assertThat(waiting.at("/result/actionStatus").asText()).isEqualTo("0x0000");
      assertThat(waiting.path("state").asText()).isEqualTo("RUNNING");
      assertThat(waiting.path("done").asInt()).isZero();
      post("/api/tasks/" + id + "/stop", Map.of());
      var stopped = await(id);
      assertThat(stopped.path("state").asText()).isEqualTo("STOPPED");
      assertThat(stopped.at("/result/transactionUid")).isEqualTo(waiting.at("/result/transactionUid"));
      assertThat(stopped.at("/result/report").isMissingNode()).isTrue();
      var timed = post("/api/tasks/commit", Map.of("node", "slow", "inputs", inputs, "reportTimeout", 1));
      var failed = await(json(timed).path("id").asText());
      assertThat(failed.path("state").asText()).isEqualTo("FAILED");
      assertThat(failed.at("/error/code").asText()).isEqualTo("COMMIT_REPORT_TIMEOUT");
      assertThat(failed.at("/result/report").isMissingNode()).isTrue();
      assertThat(failed.path("done").asInt()).isZero();
    } finally {
      peer.stop();
    }
  }

  @Test
  void productionSendRequiresMatchingConfirmation() throws Exception {
    Path dir = cts("in", 2);

    var missing = post("/api/tasks/store", Map.of("node", "生产PACS", "inputs", List.of(dir.toString())));
    assertThat(missing.statusCode()).isEqualTo(409);
    assertThat(json(missing).path("code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
    var wrong = post("/api/tasks/store", Map.of("node", "生产PACS", "inputs", List.of(dir.toString()),
        "confirmProduction", "测试PACS"));
    assertThat(wrong.statusCode()).isEqualTo(409);
    assertThat(json(wrong).path("code").asText()).isEqualTo("PRODUCTION_CONFIRMATION_MISMATCH");
    assertThat(received()).isZero();
    assertThat(json(get("/api/tasks")).size()).isZero();

    var confirmed = post("/api/tasks/store", Map.of("node", "生产PACS", "inputs", List.of(dir.toString()),
        "confirmProduction", "生产PACS"));
    assertThat(confirmed.statusCode()).isEqualTo(202);
    assertThat(await(json(confirmed).path("id").asText()).path("state").asText()).isEqualTo("SUCCEEDED");
    assertThat(received()).isEqualTo(2);
  }

  @Test
  void invalidStartLeavesNoTask() throws Exception {
    Path dir = cts("in", 1);

    assertThat(post("/api/tasks/store", Map.of("node", "不存在", "inputs", List.of(dir.toString()))).statusCode())
        .isEqualTo(404);
    assertThat(post("/api/tasks/store", Map.of("node", "测试PACS",
        "inputs", List.of(data.resolve("none").toString()))).statusCode()).isEqualTo(404);
    assertThat(post("/api/tasks/edit", Map.of("inputs", List.of(dir.toString()),
        "sets", Map.of("(0010,0020):LO", "X"), "outputDir", dir.resolve("out").toString())).statusCode())
        .isEqualTo(400);
    assertThat(post("/api/tasks/edit", Map.of("inputs", List.of("relative"),
        "sets", Map.of("(0010,0020):LO", "X"), "outputDir", data.resolve("out").toString())).statusCode())
        .isEqualTo(400);
    assertThat(json(get("/api/tasks")).size()).isZero();
  }

  @Test
  void stopThenResumeStore() throws Exception {
    Path dir = cts("in", 50);

    String id = json(post("/api/tasks/store", Map.of("node", "测试PACS", "inputs", List.of(dir.toString()))))
        .path("id").asText();
    assertThat(post("/api/tasks/" + id + "/stop", Map.of()).statusCode()).isEqualTo(200);
    JsonNode stopped = await(id);

    assertThat(stopped.path("state").asText()).as(stopped.toString()).isEqualTo("STOPPED");
    int sent = stopped.at("/result/succeeded").asInt();
    assertThat(stopped.at("/result/notSent").asInt()).isEqualTo(50 - sent).isPositive();

    Map<String, Object> resume = new HashMap<>();
    resume.put("node", "测试PACS");
    resume.put("inputs", List.of());
    resume.put("resumeJobId", stopped.at("/result/jobId").asText());
    JsonNode second = await(json(post("/api/tasks/store", resume)).path("id").asText());
    assertThat(second.path("state").asText()).as(second.toString()).isEqualTo("SUCCEEDED");
    assertThat(received()).isEqualTo(50);
  }

  @Test
  void resumeTargetsTheJobNodeAndItsConfirmation() throws Exception {
    Path dir = cts("in", 50);
    String id = json(post("/api/tasks/store", Map.of("node", "生产PACS", "inputs", List.of(dir.toString()),
        "confirmProduction", "生产PACS"))).path("id").asText();
    post("/api/tasks/" + id + "/stop", Map.of());
    JsonNode stopped = await(id);
    String jobId = stopped.at("/result/jobId").asText();
    long before = received();

    var unconfirmed = post("/api/tasks/store", Map.of("resumeJobId", jobId));
    assertThat(unconfirmed.statusCode()).as(unconfirmed.body()).isEqualTo(409);
    assertThat(json(unconfirmed).path("code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
    var otherNode = post("/api/tasks/store", Map.of("resumeJobId", jobId, "node", "测试PACS"));
    assertThat(otherNode.statusCode()).as(otherNode.body()).isEqualTo(400);
    assertThat(received()).isEqualTo(before);

    var confirmed = post("/api/tasks/store", Map.of("resumeJobId", jobId, "confirmProduction", "生产PACS"));
    assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(202);
    JsonNode done = await(json(confirmed).path("id").asText());
    assertThat(done.at("/result/node/name").asText()).isEqualTo("生产PACS");
    assertThat(received()).isEqualTo(50);
  }

  @Test
  void resumeKeepsTlsOfTheJobNode() throws Exception {
    Path certs = Files.createDirectories(data.resolve("certs"));
    Path serverP12 = io.dcmknife.testing.TestTls.keypair(certs, "server", "pacs-web");
    io.dcmknife.testing.TestTls.exportPem(serverP12, home.resolve("config/tls/ca/hospital.pem"));
    Path dir = cts("tls-resume", 1);
    try (var tlsScp = io.dcmknife.testing.TestScp.startTls("TLSPACS", serverP12, null)) {
      nodes.add(new Node("TLS节点", "TLSPACS", "127.0.0.1", tlsScp.port(), false, null, new Node.TlsConfig(true)),
          false);
      // 对端此时不提供存储服务，首次发送失败，留下可续传的任务
      JsonNode first = await(json(post("/api/tasks/store",
          Map.of("node", "TLS节点", "inputs", List.of(dir.toString())))).path("id").asText());
      assertThat(first.at("/result/failed").asInt()).as(first.toString()).isOne();
      assertThat(first.at("/associations/0/tls/protocol").asText()).startsWith("TLSv1.");
      tlsScp.withService(new org.dcm4che3.net.service.BasicCStoreSCP("*"));

      JsonNode second = await(json(post("/api/tasks/store",
          Map.of("resumeJobId", first.at("/result/jobId").asText()))).path("id").asText());

      assertThat(second.at("/associations/0/tls/protocol").asText()).as(second.toString()).startsWith("TLSv1.");
      assertThat(second.at("/result/succeeded").asInt()).as(second.toString()).isOne();
    }
  }

  @Test
  void sameJobCannotBeResumedTwiceAtOnce() throws Exception {
    Path dir = cts("in", 200);
    String id = json(post("/api/tasks/store", Map.of("node", "测试PACS", "inputs", List.of(dir.toString()))))
        .path("id").asText();
    post("/api/tasks/" + id + "/stop", Map.of());
    String jobId = await(id).at("/result/jobId").asText();

    var first = post("/api/tasks/store", Map.of("resumeJobId", jobId));
    var second = post("/api/tasks/store", Map.of("resumeJobId", jobId));

    assertThat(first.statusCode()).isEqualTo(202);
    assertThat(second.statusCode()).as(second.body()).isEqualTo(409);
    assertThat(json(second).path("code").asText()).isEqualTo("JOB_BUSY");
    assertThat(await(json(first).path("id").asText()).path("state").asText()).isEqualTo("SUCCEEDED");
    assertThat(received()).isEqualTo(200);
  }

  @Test
  void batchEditWritesOutputs() throws Exception {
    Path dir = cts("in", 3);
    Path out = data.resolve("out");

    JsonNode done = await(json(post("/api/tasks/edit", Map.of("inputs", List.of(dir.toString()),
        "sets", Map.of("(0010,0020):LO", "B1"), "outputDir", out.toString()))).path("id").asText());

    assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("SUCCEEDED");
    assertThat(done.path("kind").asText()).isEqualTo("edit");
    try (Stream<Path> files = Files.list(out)) {
      assertThat(files.map(TestDicom::read).map(a -> a.getString(Tag.PatientID))).containsExactly("B1", "B1", "B1");
    }
  }

  @Test
  void anonReportsMappingFile() throws Exception {
    Path dir = cts("in", 2);

    JsonNode done = await(json(post("/api/tasks/anon", Map.of("inputs", List.of(dir.toString()),
        "outputDir", data.resolve("anon").toString()))).path("id").asText());

    assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("SUCCEEDED");
    assertThat(Path.of(done.at("/result/mappingFile").asText())).exists();
    try (Stream<Path> files = Files.walk(data.resolve("anon"))) {
      assertThat(files.filter(Files::isRegularFile).map(TestDicom::read)
          .map(a -> a.getString(Tag.PatientName))).hasSize(2).allMatch(n -> n.startsWith("ANON"));
    }
  }

  /** 测试类路径上没有编解码库：建任务之前就要报错。 */
  @Test
  void transcodeWithoutCodecCreatesNoTask() throws Exception {
    Path dir = cts("in", 1);

    var response = post("/api/tasks/transcode", Map.of("inputs", List.of(dir.toString()),
        "outputDir", data.resolve("jxl").toString(), "to", "jxl-lossless"));

    assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
    assertThat(json(response).path("code").asText()).isEqualTo("CODEC_UNAVAILABLE");
    assertThat(http.send(HttpRequest.newBuilder(URI.create(server.url() + "/api/tasks")).build(),
        HttpResponse.BodyHandlers.ofString()).body()).isEqualTo("[]");
    assertThat(data.resolve("jxl")).doesNotExist();
  }

  @Test
  void transcodeRequiresOutputDir() throws Exception {
    var response = post("/api/tasks/transcode", Map.of("inputs", List.of(cts("in", 1).toString()),
        "to", "jxl-lossless"));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
    assertThat(json(response).path("code").asText()).isEqualTo("INVALID_ARGUMENT");
  }

  @Test
  void charsetFixBatch() throws Exception {
    for (String name : List.of("a.dcm", "b.dcm")) {
      TestDicom.writeRawText(data.resolve("in/" + name), "ISO_IR 100", Tag.PatientName, VR.PN,
          "张三".getBytes(Charset.forName("GB18030")));
    }
    Path out = data.resolve("out");

    JsonNode done = await(json(post("/api/tasks/charset-fix", Map.of("inputs", List.of(data.resolve("in").toString()),
        "from", "gb18030", "to", "utf8", "outputDir", out.toString()))).path("id").asText());

    assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("SUCCEEDED");
    for (String name : List.of("a.dcm", "b.dcm")) {
      var fixed = TestDicom.read(out.resolve(name));
      assertThat(fixed.getString(Tag.SpecificCharacterSet)).isEqualTo("ISO_IR 192");
      assertThat(fixed.getString(Tag.PatientName)).isEqualTo("张三");
    }
  }

  @Test
  void unknownTaskIs404() throws Exception {
    assertThat(get("/api/tasks/nope").statusCode()).isEqualTo(404);
  }

  @Test
  void simulatedListenersReceiveAndQueryIndependently() throws Exception {
    String store = "/api/scp/store";
    String mwl = "/api/scp/mwl";
    Path target = data.resolve("received");
    var options = Map.of("aet", "LOCAL", "port", 0, "path", target.toString());
    var started = json(post(store + "/start", options));
    int port = started.at("/summary/port").asInt();
    assertThat(port).as(started.toString()).isPositive();
    assertThat(post(store + "/start", options).statusCode()).isEqualTo(400);
    nodes.add(new Node("local", "LOCAL", "127.0.0.1", port, false, null, null), false);

    Path file = Files.writeString(data.resolve("list.json"), "[{\"patientId\":\"P1\"}]");
    var worklist = Map.of("aet", "MYRIS", "port", 0, "path", file.toString());
    int findPort = json(post(mwl + "/start", worklist)).at("/summary/port").asInt();
    var task = json(post("/api/tasks/store", Map.of("node", "local", "inputs", List.of(cts("ct", 2).toString()))));
    assertThat(await(task.path("id").asText()).at("/result/succeeded").asInt()).isEqualTo(2);
    var stopped = json(post(store + "/stop", Map.of()));
    assertThat(stopped.path("running").asBoolean()).isFalse();
    assertThat(stopped.at("/summary/filesStored").asInt()).isEqualTo(2);
    assertThat(stopped.path("events").toString()).contains("file_stored", "scp_stopped");
    try (var files = Files.walk(target)) {
      assertThat(files.filter(Files::isRegularFile).count()).isEqualTo(2);
    }
    var keys = new Attributes();
    keys.setNull(Tag.PatientID, VR.LO);
    var matches = TestFinder.find(findPort, "MYRIS", UID.ModalityWorklistInformationModelFind, keys);
    assertThat(matches).extracting(a -> a.getString(Tag.PatientID)).containsExactly("P1");
    assertThat(json(get(mwl)).path("events").toString()).contains("mwl_query");
    var restart = Map.of("aet", "LOCAL", "port", port, "path", target.toString());
    assertThat(json(post(store + "/start", restart)).path("events").size()).isEqualTo(1);
  }

  @Test
  void failedStartLeavesListenerIdle() throws Exception {
    Path file = data.resolve("list.json");
    var options = Map.of("aet", "RIS", "port", scp.port(), "path", file.toString());
    for (String invalid : List.of("null", "[null]", "[] []")) {
      Files.writeString(file, invalid);
      assertThat(post("/api/scp/mwl/start", options).statusCode()).isEqualTo(400);
    }
    Files.writeString(file, "[]");
    assertThat(post("/api/scp/mwl/start", options).statusCode()).isEqualTo(409);
    assertThat(json(get("/api/scp/mwl")).path("running").asBoolean()).isFalse();
  }

  @Test
  void closingUiReleasesListenerPort() throws Exception {
    var options = Map.of("aet", "LOCAL", "port", 0, "path", data.toString());
    int port = json(post("/api/scp/store/start", options)).at("/summary/port").asInt();
    assertThat(port).isPositive();
    server.close();
    server = null;
    try (var socket = new java.net.ServerSocket(port, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
      assertThat(socket.isBound()).isTrue();
    }
  }

  @Test
  void worklistEditsReloadDuringFindAndRejectStaleSaves() throws Exception {
    String api = "/api/scp/mwl/worklist/";
    Path path = data.resolve("new.json");
    var file = Map.of("path", path.toString());
    var empty = json(post(api + "open", file));
    assertThat(empty.path("revision").asText()).isEqualTo("new");
    assertThat(path).doesNotExist();
    var rows = json(post(api + "import", Map.of("format", "csv",
        "text", "patientId,patientName,modality\nP01,\"测试,一\",CT\n")));
    assertThat(rows.at("/0/patientName").asText()).isEqualTo("测试,一");
    var draft = Map.of("path", path.toString(), "document", Map.of("revision", "new", "entries", rows));
    var saved = json(post(api + "save", draft));
    assertThat(post(api + "save", draft).statusCode()).isEqualTo(400);
    int port = json(post("/api/scp/mwl/start", Map.of("path", path.toString(), "aet", "RIS", "port", 0)))
        .at("/summary/port").asInt();
    var keys = new Attributes();
    keys.setNull(Tag.PatientID, VR.LO);
    assertThat(TestFinder.find(port, "RIS", UID.ModalityWorklistInformationModelFind, keys))
        .extracting(a -> a.getString(Tag.PatientID)).containsExactly("P01");
    var changed = Map.of("revision", saved.path("revision"), "entries", List.of(Map.of("patientId", "P02")));
    assertThat(post(api + "save", Map.of("path", path.toString(), "document", changed)).statusCode()).isEqualTo(200);
    assertThat(TestFinder.find(port, "RIS", UID.ModalityWorklistInformationModelFind, keys))
        .extracting(a -> a.getString(Tag.PatientID)).containsExactly("P02");
    Files.writeString(path, "[]");
    assertThat(post(api + "save", Map.of("path", path.toString(), "document", saved)).statusCode()).isEqualTo(400);
    assertThat(Files.readString(path)).isEqualTo("[]");
  }

  @Test
  void csvRoundTripPreservesFieldsAndAllowsRemovingLastRow() throws Exception {
    String api = "/api/scp/mwl/worklist/";
    String path = data.resolve("worklist.csv").toString();
    var entries = json(post(api + "import", Map.of("format", "json",
        "text", "[{\"patientName\":\"张,三\",\"patientId\":\"001\",\"scheduledProcedureStepId\":\"007\"}]")));
    var doc = Map.of("revision", "new", "entries", entries);
    var result = post(api + "save", Map.of("path", path, "document", doc));
    assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
    var reopened = json(post(api + "open", Map.of("path", path)));
    assertThat(reopened.at("/entries/0/patientName").asText()).isEqualTo("张,三");
    assertThat(reopened.at("/entries/0/scheduledProcedureStepId").asText()).isEqualTo("007");
    var cleared = Map.of("revision", reopened.path("revision"), "entries", List.of());
    assertThat(post(api + "save", Map.of("path", path, "document", cleared)).statusCode()).isEqualTo(200);
    assertThat(json(post(api + "open", Map.of("path", path))).path("entries").size()).isZero();
    assertThat(Files.readString(Path.of(path))).contains("patientId");
    assertThat(post(api + "import", Map.of("format", "json", "text", "[null]")).statusCode()).isEqualTo(400);
  }

  @Test
  void generateRunsAsBatch() throws Exception {
    var body = Map.of("template", "builtin:CT", "outputDir", data.resolve("generated").toString(),
        "studies", 2, "series", 2, "instances", 3);
    var task = post("/api/tasks/gen", body);
    assertThat(task.statusCode()).as(task.body()).isEqualTo(202);
    JsonNode done = await(json(task).path("id").asText());
    assertThat(done.at("/result/succeeded").asInt()).as(done.toString()).isEqualTo(12);
    assertThat(done.path("done").asInt()).isEqualTo(12);
    assertThat(done.path("recent").size()).isEqualTo(12);
  }

  private Path cts(String name, int n) {
    Path dir = data.resolve(name);
    String study = TestDicom.newUid();
    for (int i = 0; i < n; i++) {
      TestDicom.ct().study(study).write(dir.resolve(String.format("%03d.dcm", i)));
    }
    return dir;
  }

  private long received() throws Exception {
    if (!Files.exists(data.resolve("recv"))) {
      return 0;
    }
    try (Stream<Path> files = Files.walk(data.resolve("recv"))) {
      return files.filter(Files::isRegularFile).count();
    }
  }

  private JsonNode await(String id) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    JsonNode s = json(get("/api/tasks/" + id));
    while ("RUNNING".equals(s.path("state").asText()) && System.nanoTime() < deadline) {
      Thread.sleep(100);
      s = json(get("/api/tasks/" + id));
    }
    return s;
  }

  private HttpResponse<String> get(String path) throws Exception {
    return http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> post(String path, Object body) throws Exception {
    var request = request(path).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body))).build();
    return http.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create(server.url() + path))
        .timeout(Duration.ofSeconds(10)).header("X-Dcmknife-Request", "1");
  }

  private static JsonNode json(HttpResponse<String> response) throws Exception {
    return MAPPER.readTree(response.body());
  }
}
