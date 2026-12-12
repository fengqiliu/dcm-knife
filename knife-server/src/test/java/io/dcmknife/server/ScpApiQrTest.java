package io.dcmknife.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.net.Timeouts;
import io.dcmknife.core.scu.FindRequest;
import io.dcmknife.core.scu.FindService;
import io.dcmknife.core.scu.Level;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestSender;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class ScpApiQrTest {
  static final String STUDY = "1.2.42.1";

  private final ObjectMapper json = new ObjectMapper();
  private final HttpClient http = HttpClient.newHttpClient();
  @TempDir Path home;
  Path dir;
  UiServer server;

  @BeforeEach
  void start() {
    var paths = AppPaths.resolve(home, null);
    dir = paths.received();
    for (int i = 1; i <= 2; i++) {
      TestDicom.ct().patient("ZHANG^SAN", "P1").study(STUDY).write(dir.resolve(i + ".dcm"));
    }
    server = UiServer.start(paths, 0);
  }

  @AfterEach
  void close() {
    http.close();
    server.close();
  }

  private JsonNode call(String method, String path, Object body, int status) throws Exception {
    var builder = HttpRequest.newBuilder(URI.create(server.url() + path)).timeout(Duration.ofSeconds(10))
        .header("X-Dcmknife-Request", "1");
    builder = body == null ? builder.method(method, HttpRequest.BodyPublishers.noBody())
        : builder.method(method, HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
    var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    return json.readTree(response.body());
  }

  private JsonNode await(String kind, Predicate<JsonNode> condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (true) {
      var state = call("GET", "/api/scp/" + kind, null, 200);
      if (condition.test(state)) {
        return state;
      }
      assertThat(System.nanoTime()).as("等待状态：" + state).isLessThan(deadline);
      Thread.sleep(50);
    }
  }

  private static boolean listening(JsonNode s) {
    return s.path("running").asBoolean() && s.at("/summary/port").asInt() > 0;
  }

  private static int studies(int port) {
    try (var c = new ScuConnector("DCMKNIFE", Timeouts.defaults(), false, null)) {
      var r = new FindService().find(c, new FindRequest(new Node(null, "QRSCP", "127.0.0.1", port, false, null,
          null), Level.STUDY, Map.of(TagPath.parse("PatientID"), "P1"), List.of(), "study-root", 0));
      assertThat(r.error()).isNull();
      return r.count();
    }
  }

  @Test
  void startIndexesThenServesFind() throws Exception {
    var started = call("POST", "/api/scp/qr/start", Map.of("aet", "QRSCP", "port", 0, "path", dir.toString()), 200);
    assertThat(started.path("running").asBoolean()).isTrue();

    var state = await("qr", ScpApiQrTest::listening);

    assertThat(state.at("/index/done").asBoolean()).isTrue();
    assertThat(state.at("/index/indexed").asInt()).isEqualTo(2);
    assertThat(studies(state.at("/summary/port").asInt())).isEqualTo(1);
    var after = await("qr", s -> s.path("events").toString().contains("qr_query"));
    assertThat(after.path("events").toString()).contains("匹配 1 条");
  }

  @Test
  void storeListenerFeedsIndex() throws Exception {
    var store = call("POST", "/api/scp/store/start", Map.of("aet", "STORE", "port", 0, "path", dir.toString()), 200);
    call("POST", "/api/scp/qr/start", Map.of("aet", "QRSCP", "port", 0, "path", dir.toString()), 200);
    int qrPort = await("qr", ScpApiQrTest::listening).at("/summary/port").asInt();
    Path extra = TestDicom.ct().patient("ZHANG^SAN", "P1").write(home.resolve("src/new.dcm"));

    assertThat(TestSender.send(store.at("/summary/port").asInt(), "STORE", "CT01", extra)).isZero();

    assertThat(studies(qrPort)).isEqualTo(2);
  }

  @Test
  void reindexWhileRunningIs409() throws Exception {
    call("POST", "/api/scp/qr/start", Map.of("aet", "QRSCP", "port", 0, "path", dir.toString()), 200);
    await("qr", ScpApiQrTest::listening);

    var error = call("POST", "/api/scp/qr/reindex", Map.of("path", dir.toString()), 409);
    assertThat(error.path("message").asText()).contains("停止");
  }

  @Test
  void reindexWhenStoppedReportsProgress() throws Exception {
    var state = call("POST", "/api/scp/qr/reindex", Map.of("path", dir.toString()), 200);
    assertThat(state.path("running").asBoolean()).isFalse();

    var done = await("qr", s -> s.at("/index/done").asBoolean());

    assertThat(done.at("/index/indexed").asInt()).isEqualTo(2);
    assertThat(done.path("running").asBoolean()).isFalse();
  }

  @Test
  void stopReturnsToStopped() throws Exception {
    call("POST", "/api/scp/qr/start", Map.of("aet", "QRSCP", "port", 0, "path", dir.toString()), 200);
    await("qr", ScpApiQrTest::listening);

    var stopped = call("POST", "/api/scp/qr/stop", Map.of(), 200);

    assertThat(stopped.path("running").asBoolean()).isFalse();
  }

  @Test
  void missingDirectoryRejected() throws Exception {
    var error = call("POST", "/api/scp/qr/start",
        Map.of("aet", "QRSCP", "port", 0, "path", home.resolve("nope").toString()), 404);
    assertThat(error.path("code").asText()).isEqualTo("FILE_NOT_FOUND");
  }
}
