package io.dcmknife.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.testing.TestHl7;
import io.dcmknife.testing.TestMllpPeer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class Hl7ApiTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  @TempDir Path home;
  @TempDir Path data;
  private AppPaths paths;
  private UiServer server;
  private HttpClient http;
  private Path order;

  @BeforeEach
  void start() throws Exception {
    paths = AppPaths.resolve(home, null);
    server = UiServer.start(paths, 0);
    http = HttpClient.newHttpClient();
    order = Files.writeString(data.resolve("a.hl7"),
        TestHl7.order("C1", "UNICODE UTF-8", "张三") + TestHl7.order("C2", "UNICODE UTF-8", "李四"));
  }

  @AfterEach
  void stop() {
    http.close();
    server.close();
  }

  private HttpResponse<String> send(String method, String path, Object body) throws Exception {
    return http.send(HttpRequest.newBuilder(URI.create(server.url() + path)).header("X-Dcmknife-Request", "1")
        .header("Content-Type", "application/json")
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body))).build(),
        HttpResponse.BodyHandlers.ofString(UTF_8));
  }

  private JsonNode finished(HttpResponse<String> started) throws Exception {
    assertThat(started.statusCode()).as(started.body()).isEqualTo(202);
    String id = MAPPER.readTree(started.body()).path("id").asText();
    while (true) {
      JsonNode task = MAPPER.readTree(send("GET", "/api/tasks/" + id, null).body());
      if (!task.path("state").asText().equals("RUNNING")) {
        return task;
      }
      Thread.sleep(20);
    }
  }

  private Map<String, Object> body(int port) {
    var body = new HashMap<String, Object>();
    body.put("target", "127.0.0.1:" + port);
    body.put("inputs", List.of(order.toString()));
    return body;
  }

  @Test
  void inspectListsMessages() throws Exception {
    var r = send("POST", "/api/hl7/inspect", Map.of("path", order.toString()));
    assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
    JsonNode j = MAPPER.readTree(r.body());
    assertThat(j.path("path").asText()).isEqualTo(order.toString());
    assertThat(j.path("messages")).hasSize(2);
    assertThat(j.at("/messages/0/segments").toString()).contains("PID-5", "患者姓名", "张三");
    assertThat(j.at("/messages/0/charset/verdict").asText()).isEqualTo("OK");
  }

  @Test
  void inspectRejectsOtherFiles() throws Exception {
    Path text = Files.writeString(data.resolve("a.txt"), "hello");
    var r = send("POST", "/api/hl7/inspect", Map.of("path", text.toString()));
    assertThat(r.statusCode()).isEqualTo(422);
    assertThat(r.body()).contains("NOT_HL7");
    assertThat(send("POST", "/api/hl7/inspect", Map.of("path", data.resolve("none").toString())).statusCode())
        .isEqualTo(404);
    assertThat(send("POST", "/api/hl7/inspect", Map.of()).statusCode()).isEqualTo(400);
  }

  @Test
  void sendsEveryMessageInTheFile() throws Exception {
    try (var peer = TestMllpPeer.acking("AA")) {
      JsonNode task = finished(send("POST", "/api/tasks/hl7", body(peer.port())));
      assertThat(task.path("state").asText()).as(task.toString()).isEqualTo("SUCCEEDED");
      assertThat(task.path("kind").asText()).isEqualTo("hl7");
      assertThat(task.path("title").asText()).contains("127.0.0.1:" + peer.port());
      assertThat(task.at("/result/accepted").asInt()).isEqualTo(2);
      assertThat(task.path("done").asInt()).isEqualTo(2);
      assertThat(task.path("total").asInt()).isEqualTo(2);
    }
  }

  @Test
  void productionHostNeedsConfirmationOnAnyPort() throws Exception {
    new NodeStore(paths).add(new Node("pacs", "PACS", "127.0.0.1", 104, true, null, null), false);
    try (var peer = TestMllpPeer.acking("AA")) {
      var body = body(peer.port());
      var blocked = send("POST", "/api/tasks/hl7", body);
      assertThat(blocked.statusCode()).isEqualTo(409);
      JsonNode j = MAPPER.readTree(blocked.body());
      assertThat(j.path("code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
      assertThat(j.path("confirmationNode").asText()).isEqualTo("pacs");
      body.put("confirmProduction", "other");
      assertThat(send("POST", "/api/tasks/hl7", body).statusCode()).isEqualTo(409);
      assertThat(peer.connections()).isZero();
      body.put("confirmProduction", "pacs");
      assertThat(finished(send("POST", "/api/tasks/hl7", body)).path("state").asText()).isEqualTo("SUCCEEDED");
    }
  }

  @Test
  void rejectionKeepsTheResult() throws Exception {
    try (var peer = TestMllpPeer.acking("AE", "AA")) {
      JsonNode task = finished(send("POST", "/api/tasks/hl7", body(peer.port())));
      assertThat(task.path("state").asText()).isEqualTo("FAILED");
      assertThat(task.at("/error/code").asText()).isEqualTo("HL7_REJECTED");
      assertThat(task.at("/result/items/0/ack/code").asText()).isEqualTo("AE");
      assertThat(task.at("/result/items/1/outcome").asText()).isEqualTo("ACCEPTED");
      assertThat(task.path("failed").asInt()).isEqualTo(1);
    }
  }

  @Test
  void stoppedTaskKeepsTheUnknownOutcome() throws Exception {
    try (var peer = TestMllpPeer.start((n, message, socket) -> { })) {
      var started = send("POST", "/api/tasks/hl7", body(peer.port()));
      String id = MAPPER.readTree(started.body()).path("id").asText();
      while (peer.received().isEmpty()) {
        Thread.sleep(10);
      }
      send("POST", "/api/tasks/" + id + "/stop", Map.of());
      JsonNode task = finished(started);
      assertThat(task.path("state").asText()).isEqualTo("STOPPED");
      assertThat(task.at("/result/items/0/outcome").asText()).isEqualTo("UNKNOWN");
      assertThat(task.at("/result/items/1/outcome").asText()).isEqualTo("NOT_SENT");
    }
  }

  @Test
  void invalidRequestsDoNotCreateTasks() throws Exception {
    var body = body(1);
    body.put("target", "");
    assertThat(send("POST", "/api/tasks/hl7", body).statusCode()).isEqualTo(400);
    body = body(1);
    body.put("inputs", List.of());
    assertThat(send("POST", "/api/tasks/hl7", body).statusCode()).isEqualTo(400);
    body.put("inputs", List.of(order.toString(), Files.writeString(data.resolve("b.txt"), "x").toString()));
    assertThat(send("POST", "/api/tasks/hl7", body).statusCode()).isEqualTo(422);
    assertThat(MAPPER.readTree(send("GET", "/api/tasks", null).body())).isEmpty();
  }

  @Test
  void receiverStartsStopsAndListsMessages() throws Exception {
    Path dir = data.resolve("in");
    var started = send("POST", "/api/scp/hl7/start",
        Map.of("aet", "MYRIS", "port", 0, "path", dir.toString(), "ack", "ae", "ackDelay", 0));
    assertThat(started.statusCode()).as(started.body()).isEqualTo(200);
    int port = MAPPER.readTree(started.body()).at("/summary/port").asInt();
    assertThat(send("GET", "/api/activity", null).body()).contains("HL7 模拟服务");
    JsonNode task = finished(send("POST", "/api/tasks/hl7", body(port)));
    assertThat(task.at("/result/rejected").asInt()).isEqualTo(2);

    JsonNode stopped = MAPPER.readTree(send("POST", "/api/scp/hl7/stop", Map.of()).body());
    assertThat(stopped.path("running").asBoolean()).isFalse();
    assertThat(stopped.at("/summary/filesStored").asInt()).isEqualTo(2);
    JsonNode received = null;
    for (JsonNode e : stopped.path("events")) {
      if (e.path("event").asText().equals("hl7_received")) {
        received = e;
      }
    }
    assertThat(received).isNotNull();
    assertThat(received.at("/data/controlId").asText()).isEqualTo("C1");
    assertThat(received.path("detail").asText()).contains("ORM^O01", "AE");
    assertThat(stopped.path("events").toString()).doesNotContain("张三");
  }

  @Test
  void receiverRejectsBadOptions() throws Exception {
    for (var bad : List.of(Map.of("ack", "xx"), Map.of("ackDelay", 301))) {
      var body = new HashMap<String, Object>(bad);
      body.putAll(Map.of("aet", "MYRIS", "port", 0, "path", data.resolve("in").toString()));
      assertThat(send("POST", "/api/scp/hl7/start", body).statusCode()).as(bad.toString()).isEqualTo(400);
    }
    var snapshot = MAPPER.readTree(send("GET", "/api/scp/hl7", null).body());
    assertThat(snapshot.path("running").asBoolean()).isFalse();
    assertThat(snapshot.path("path").asText()).isEqualTo(paths.data().resolve("hl7").toString());
  }
}
