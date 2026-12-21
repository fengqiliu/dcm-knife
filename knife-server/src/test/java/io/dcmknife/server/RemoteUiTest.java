package io.dcmknife.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.testing.TestDicom;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipInputStream;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RemoteUiTest {
  private final ObjectMapper json = new ObjectMapper();
  private final String token = UUID.randomUUID().toString();
  private String base;
  private String session;
  private HttpClient client;

  @Test
  void requiresExplicitRemoteToken(@TempDir Path home) {
    var paths = AppPaths.resolve(home, null);
    assertThatThrownBy(() -> UiServer.start(paths, 0, "0.0.0.0", " ", null))
        .isInstanceOf(KnifeException.class).hasMessageContaining("--token");
  }

  @Test
  void loginScopeTransferAndLogout(@TempDir Path home) throws Exception {
    var paths = AppPaths.resolve(home, null);
    // 远程共享目录按真实路径比较，避免 Windows 8.3 短路径（如 ADMINI~1）造成误判
    Path root = home.toRealPath().resolve("共享");
    try (var server = UiServer.start(paths, 0, "0.0.0.0", token, root);
        var http = HttpClient.newHttpClient()) {
      base = server.url();
      client = http;
      for (String api : List.of("/files/roots", "/diagnosis", "/nodes", "/tasks", "/scp/store", "/scp/qr", "/scp/hl7")) {
        assertThat(send(api, null).statusCode()).as(api).isEqualTo(401);
      }
      assertThat(send("/query/find", Map.of()).statusCode()).isEqualTo(401);
      assertThat(send("/query/move", Map.of()).statusCode()).isEqualTo(401);
      assertThat(send("/tasks/gen", Map.of()).statusCode()).isEqualTo(401);
      assertThat(send("/tasks/commit", Map.of()).statusCode()).isEqualTo(401);
      assertThat(send("/tasks/mpps", Map.of()).statusCode()).isEqualTo(401);
      assertThat(send("/tasks/hl7", Map.of()).statusCode()).isEqualTo(401);
      assertThat(send("/hl7/inspect", Map.of()).statusCode()).isEqualTo(401);
      assertThat(send("/session/login", Map.of("token", "wrong")).statusCode()).isEqualTo(401);
      var login = send("/session/login", Map.of("token", token));
      session = json.readTree(login.body()).path("session").asText();
      assertThat(session).isNotBlank().isNotEqualTo(token);
      assertThat(json.readTree(send("/files/roots", null).body()).size()).isOne();
      assertThat(send("/tasks/gen", Map.of("template", "builtin:CT", "outputDir", home.toString(),
          "studies", 1, "series", 1, "instances", 1)).statusCode()).isEqualTo(403);
      assertThat(send("/tasks/gen", Map.of("template", home.resolve("outside.dcm").toString(),
          "outputDir", root.toString(), "studies", 1, "series", 1, "instances", 1)).statusCode()).isEqualTo(403);
      assertThat(send("/files?path=" + enc(home), null).statusCode()).isEqualTo(403);
      assertThat(send("/scp/mwl/worklist/open", Map.of("path", home.resolve("outside.json").toString()))
          .statusCode()).isEqualTo(403);
      assertThat(send("/tasks/edit", Map.of("inputs", List.of(home.toString()))).statusCode()).isEqualTo(403);
      assertThat(send("/tasks/commit", Map.of("inputs", List.of(home.toString()), "node", "pacs")).statusCode())
          .isEqualTo(403);
      String outside = home.resolve("outside.hl7").toString();
      assertThat(send("/hl7/inspect", Map.of("path", outside)).statusCode()).isEqualTo(403);
      assertThat(send("/tasks/hl7", Map.of("target", "127.0.0.1:1", "inputs", List.of(outside))).statusCode())
          .isEqualTo(403);
      assertThat(send("/scp/hl7/start", Map.of("aet", "RIS", "port", 0, "path", home.toString())).statusCode())
          .isEqualTo(403);
      assertThat(send("/files/download", Map.of("paths", List.of(home.toString()))).statusCode()).isEqualTo(403);
      var dataset = TestDicom.ct().attributes();
      dataset.setInt(Tag.Rows, VR.US, 1024);
      dataset.setInt(Tag.Columns, VR.US, 1024);
      dataset.setBytes(Tag.PixelData, VR.OW, new byte[2 * 1024 * 1024]);
      byte[] bytes = Files.readAllBytes(TestDicom.writeAttributes(home.resolve("test.dcm"), dataset));
      String upload = "/files/upload?dir=" + enc(root) + "&name=";
      assertThat(send(upload + "..%2Fbad", bytes).statusCode()).isEqualTo(400);
      assertThat(send(upload + "bad", new byte[23]).statusCode()).isEqualTo(422);
      assertThat(send(upload + "one.dcm", bytes).statusCode()).isEqualTo(201);
      assertThat(send(upload + "one.dcm", bytes).statusCode()).isEqualTo(400);
      assertThat(send(upload + "two", bytes).statusCode()).isEqualTo(201);
      String first = root.resolve("one.dcm").toString();
      String second = root.resolve("two.dcm").toString();
      assertThat(send("/files/download", Map.of("paths", List.of(first))).body()).isEqualTo(bytes);
      var batch = send("/files/download", Map.of("paths", List.of(first, second)));
      try (var zip = new ZipInputStream(new ByteArrayInputStream(batch.body()))) {
        for (int i = 0; i < 2; i++) {
          assertThat(zip.getNextEntry()).isNotNull();
          assertThat(zip.readAllBytes()).isEqualTo(bytes);
        }
        assertThat(zip.getNextEntry()).isNull();
      }
      try (var files = Files.list(root)) {
        assertThat(files.count()).isEqualTo(2);
      }
      var crossOrigin = HttpRequest.newBuilder(URI.create(base + "/api/nodes"))
          .header("Authorization", "Bearer " + session).header("Origin", "http://other.test").GET().build();
      assertThat(client.send(crossOrigin, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
      assertThat(send("/session/logout", Map.of()).statusCode()).isEqualTo(200);
      assertThat(send("/files/roots", null).statusCode()).isEqualTo(401);
    }
  }

  private static String enc(Path path) {
    return URLEncoder.encode(path.toString(), StandardCharsets.UTF_8);
  }

  private HttpResponse<byte[]> send(String path, Object body) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(base + "/api" + path)).timeout(Duration.ofSeconds(10));
    if (session != null) request.header("Authorization", "Bearer " + session);
    if (body != null) {
      request.header("X-Dcmknife-Request", "1");
      request.POST(HttpRequest.BodyPublishers.ofByteArray(body instanceof byte[] b ? b : json.writeValueAsBytes(body)));
    }
    return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
  }
}
