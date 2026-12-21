package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.dcmknife.testing.TestScp;
import java.io.ByteArrayOutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class UiCommandTest {
  @TempDir Path home;

  @Test
  void remoteModeRequiresTokenBeforeBinding() {
    var failure = CliHarness.withHome(home).run("ui", "--listen", "0.0.0.0", "--no-open", "--format", "json");
    assertThat(failure.exitCode()).isEqualTo(2);
    assertThat(failure.stdout()).contains("INVALID_ARGUMENT", "--token");
  }

  @Test
  void servesNodeWorkflowAndSharesCliConfiguration() throws Exception {
    var stdout = new ByteArrayOutputStream();
    var stderr = new ByteArrayOutputStream();
    var exit = new CompletableFuture<Integer>();
    var args = new String[]{"ui", "--no-open", "--format", "json", "--home", home.toString()};
    try (var out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
        var err = new PrintStream(stderr, true, StandardCharsets.UTF_8);
        var peer = TestScp.start("ECHOSCP").withEcho();
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
      Thread ui = Thread.ofPlatform().daemon().start(() -> {
        try {
          exit.complete(Main.run(args, out, err));
        } catch (Throwable e) {
          exit.completeExceptionally(e);
        }
      });
      try {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!stdout.toString(StandardCharsets.UTF_8).contains("\n") && !exit.isDone()
            && System.nanoTime() < deadline) {
          Thread.sleep(20);
        }
        JsonNode started = CliHarness.MAPPER.readTree(stdout.toByteArray());
        assertThat(started).as(stderr.toString(StandardCharsets.UTF_8)).isNotNull();
        assertThat(started.path("ok").asBoolean()).as(started.toString()).isTrue();
        ContractAssertions.assertValid("ui", started);
        String url = started.at("/result/url").asText();

        var page = send(http, url, "GET", "/", null);
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("节点管理", "/assets/");
        var script = java.util.regex.Pattern.compile("/assets/[^\"]+\\.js").matcher(page.body());
        assertThat(script.find()).isTrue();
        assertThat(send(http, url, "GET", script.group(), null).body()).contains("文件检查", "/api/files/inspect", "发送", "批处理", "/api/tasks/store",
            "存储承诺", "#/commit", "/api/tasks/commit", "#/mpps", "上报 MPPS", "/api/tasks/mpps", "回连端口", "使用 DICOM TLS",
            "模拟服务", "/api/scp/", "编辑工作列表", "/api/scp/mwl/worklist/", "诊断日志", "/api/diagnosis", "查询与获取", "/api/query/find", "/api/query/move", "/api/query/get", "C-GET", "/api/query/retry", "C-CANCEL", "dcmknife-drop", "dcmknife-drag",
            "JPEG XL 无损压缩", "jxl-lossless", "#/hl7", "/api/hl7/inspect", "/api/tasks/hl7", "发送 HL7 消息", "HL7 · 模拟接收消息");
        assertThat(json(send(http, url, "GET", "/api/nodes", null)).size()).isZero();

        String node = """
            {"name":"质控设备","aet":"ECHOSCP","host":"127.0.0.1","port":%d,"production":false}
            """.formatted(peer.port());
        assertThat(send(http, url, "POST", "/api/nodes", node).statusCode()).isEqualTo(201);
        assertThat(send(http, url, "POST", "/api/nodes", node).statusCode()).isEqualTo(409);
        var updated = send(http, url, "PUT", "/api/nodes", node.replace("false", "true"));
        assertThat(updated.statusCode()).isEqualTo(200);
        assertThat(json(updated).path("production").asBoolean()).isTrue();

        var listed = CliHarness.withHome(home).run("node", "list", "--format", "json");
        assertThat(listed.stdoutJson().at("/result/nodes/0/name").asText()).isEqualTo("质控设备");
        assertThat(listed.stdoutJson().at("/result/nodes/0/production").asBoolean()).isTrue();

        String name = "{\"name\":\"质控设备\"}";
        JsonNode echo = json(send(http, url, "POST", "/api/nodes/echo", name));
        assertThat(echo.path("ok").asBoolean()).as(echo.toString()).isTrue();
        assertThat(echo.at("/status/hex").asText()).isEqualTo("0x0000");
        try (var reports = Files.walk(home.resolve("logs/diagnosis"))) {
          assertThat(reports.anyMatch(p -> p.toString().endsWith(".json"))).isTrue();
        }
        String api = "/api/diagnosis";
        var pageOne = json(send(http, url, "GET", api + "?aet=echoscp&direction=OUTBOUND&outcome=ESTABLISHED", null));
        assertThat(pageOne.path("total").asInt()).as(pageOne.toString()).isEqualTo(1);
        assertThat(pageOne.at("/items/0/accepted").asInt()).isPositive();
        var detail = json(send(http, url, "GET", api + "/detail?key=" + pageOne.at("/items/0/key").asText(), null));
        assertThat(detail.at("/remote/aet").asText()).isEqualTo("ECHOSCP");
        assertThat(detail.at("/presentationContexts/0/result").asText()).isEqualTo("ACCEPTED");
        assertThat(json(send(http, url, "GET", api + "?direction=INBOUND", null)).path("total").asInt()).isZero();
        assertThat(json(send(http, url, "GET", api + "/status?code=0xa700", null)).path("hex").asText())
            .isEqualTo("0xA700");
        for (String suffix : new String[]{"?size=0", "?page=-1", "?direction=other", "?from=bad",
            "?from=2026-10-01&to=2026-09-01", "/detail?key=../other", "/status?code=bad"}) {
          assertThat(send(http, url, "GET", api + suffix, null).statusCode()).as(suffix).isEqualTo(400);
        }
        assertThat(send(http, url, "GET", api + "/detail?key=20000101-000000-00000000", null).statusCode())
            .isEqualTo(404);
        var foreign = HttpRequest.newBuilder(URI.create(url + "/api/nodes"))
            .header("Origin", "http://other.test").GET().build();
        assertThat(http.send(foreign, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
        assertThat(send(http, url, "DELETE", "/api/nodes", name).statusCode()).isEqualTo(200);
        assertThat(send(http, url, "PUT", "/api/nodes", node).statusCode()).isEqualTo(404);
        assertThat(json(send(http, url, "GET", "/api/nodes", null)).size()).isZero();
      } finally {
        ui.interrupt();
        assertThat(exit.get(10, TimeUnit.SECONDS)).isZero();
      }
    }
  }

  /** 原生窗口外壳持有 stdin 管道：关闭管道（或外壳崩溃）时界面服务正常退出，不留下后台进程。 */
  @Test
  void exitsWhenStdinClosesOnlyIfAsked() throws Exception {
    var original = System.in;
    var stdout = new ByteArrayOutputStream();
    try (var pipe = new PipedOutputStream(); var in = new PipedInputStream(pipe);
        var out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
        var err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        var http = HttpClient.newHttpClient()) {
      System.setIn(in);
      var exit = new CompletableFuture<Integer>();
      Thread ui = Thread.ofPlatform().daemon().start(() -> exit.complete(
          Main.run(new String[]{"ui", "--no-open", "--exit-with-stdin", "--format", "json", "--home", home.toString()},
              out, err)));
      try {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!stdout.toString(StandardCharsets.UTF_8).contains("\n") && System.nanoTime() < deadline) {
          Thread.sleep(20);
        }
        String url = CliHarness.MAPPER.readTree(stdout.toByteArray()).at("/result/url").asText();
        pipe.write('x');
        pipe.flush();
        assertThat(send(http, url, "GET", "/api/activity", null).body()).isEqualTo("{\"running\":[]}");
        String scp = CliHarness.MAPPER.writeValueAsString(
            Map.of("aet", "STORESCP", "port", 0, "path", home.resolve("data/received").toString()));
        assertThat(send(http, url, "POST", "/api/scp/store/start", scp).statusCode()).isEqualTo(200);
        assertThat(json(send(http, url, "GET", "/api/activity", null)).at("/running/0").asText())
            .isEqualTo("Storage 模拟服务");
        assertThat(exit).isNotDone();
        pipe.close();
        assertThat(exit.get(10, TimeUnit.SECONDS)).isZero();
      } finally {
        ui.interrupt();
      }
    } finally {
      System.setIn(original);
    }
    var capabilities = CliHarness.withHome(home).run("capabilities", "--format", "json");
    assertThat(capabilities.stdout()).doesNotContain("--exit-with-stdin");
  }

  private static HttpResponse<String> send(HttpClient http, String url, String method, String path, String body)
      throws Exception {
    var request = HttpRequest.newBuilder(URI.create(url + path))
        .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json").header("X-Dcmknife-Request", "1")
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
        .build();
    return http.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static JsonNode json(HttpResponse<String> response) throws Exception {
    return CliHarness.MAPPER.readTree(response.body());
  }
}
