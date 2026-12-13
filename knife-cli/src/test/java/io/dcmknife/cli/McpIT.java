package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 以子进程运行 {@code dcmknife mcp}，经 stdin/stdout 走完整的 MCP 流程。 */
class McpIT {
  private static final ObjectMapper M = new ObjectMapper();

  @TempDir Path home;
  @TempDir Path recv;
  private final List<Client> clients = new ArrayList<>();
  private StorageScp scp;

  /** 一个 dcmknife mcp 子进程。 */
  static final class Client {
    final Process process;
    final OutputStream stdin;
    final BlockingQueue<JsonNode> messages = new LinkedBlockingQueue<>();
    final List<String> rawLines = new CopyOnWriteArrayList<>();
    final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    private int nextId = 100;

    Client(Path home, String... extra) throws IOException {
      var java = Path.of(System.getProperty("java.home"), "bin", "java");
      var classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
      List<String> cmd = new ArrayList<>(List.of(java.toString(), "-cp", classpath, Main.class.getName(), "mcp",
          "--home", home.toString()));
      cmd.addAll(List.of(extra));
      process = new ProcessBuilder(cmd).start();
      stdin = process.getOutputStream();
      Thread out = new Thread(() -> {
        try (var r = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
          String line;
          while ((line = r.readLine()) != null) {
            rawLines.add(line);
            try {
              messages.add(M.readTree(line));
            } catch (IOException e) {
              messages.add(M.createObjectNode().put("invalid", line));
            }
          }
        } catch (IOException e) {
          // 进程结束
        }
      });
      out.setDaemon(true);
      out.start();
      Thread err = new Thread(() -> {
        try {
          process.getErrorStream().transferTo(stderr);
        } catch (IOException e) {
          // 进程结束
        }
      });
      err.setDaemon(true);
      err.start();
    }

    void send(String json) throws IOException {
      stdin.write((json + "\n").getBytes(StandardCharsets.UTF_8));
      stdin.flush();
    }

    JsonNode next(Predicate<JsonNode> wanted, long seconds) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
      while (true) {
        long left = deadline - System.nanoTime();
        JsonNode m = left <= 0 ? null : messages.poll(left, TimeUnit.NANOSECONDS);
        if (m == null) {
          throw new AssertionError("没有等到期望的消息。stderr：\n" + stderr.toString(StandardCharsets.UTF_8));
        }
        if (wanted.test(m)) {
          return m;
        }
      }
    }

    JsonNode response(int id) throws InterruptedException {
      return next(m -> m.path("id").asInt(-1) == id && !m.has("method"), 60);
    }

    JsonNode request(String method, String params) throws Exception {
      int id = nextId++;
      send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":" + params + "}");
      return response(id);
    }

    JsonNode call(String tool, String arguments) throws Exception {
      return request("tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}");
    }

    void initialize(boolean elicitation) throws Exception {
      JsonNode r = request("initialize", "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":"
          + (elicitation ? "{\"elicitation\":{}}" : "{}") + ",\"clientInfo\":{\"name\":\"it\",\"version\":\"1\"}}");
      assertThat(r.at("/result/protocolVersion").asText()).isEqualTo("2025-06-18");
      send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
    }
  }

  private Client start(String... extra) throws IOException {
    Client c = new Client(home, extra);
    clients.add(c);
    return c;
  }

  @AfterEach
  void tearDown() {
    clients.forEach(c -> c.process.destroyForcibly());
    if (scp != null) {
      scp.stop();
    }
  }

  private int receiver() {
    scp = new StorageScp(new StorageScpOptions("RECV", "127.0.0.1", 0, recv, Set.of(), Set.of(), Set.of(), null),
        e -> { }, null);
    scp.start();
    return scp.port();
  }

  private long received() throws IOException {
    try (Stream<Path> s = Files.walk(recv)) {
      return s.filter(p -> p.toString().endsWith(".dcm")).count();
    }
  }

  private static String j(Path p) {
    return p.toString().replace("\\", "\\\\");
  }

  private static JsonNode element(JsonNode dataset, String keyword) {
    for (JsonNode n : dataset) {
      if (keyword.equals(n.path("keyword").asText())) {
        return n;
      }
    }
    throw new AssertionError("没有元素 " + keyword);
  }

  private static void assertAllLinesAreJsonRpc(Client c) {
    assertThat(c.rawLines).isNotEmpty().allSatisfy(line -> {
      assertThat(line).doesNotContain("\r");
      assertThat(M.readTree(line).path("jsonrpc").asText()).as(line).isEqualTo("2.0");
    });
  }

  @Test
  void fullSessionOverStdio() throws Exception {
    Client c = start();
    c.initialize(false);

    JsonNode list = c.request("tools/list", "{}");
    List<String> names = new ArrayList<>();
    list.at("/result/tools").forEach(t -> names.add(t.path("name").asText()));
    assertThat(names).contains("echo", "find", "store", "dump", "scp_store_start").doesNotContain("ui", "mcp");

    try (var echo = TestScp.start("ECHOSCP").withEcho()) {
      JsonNode r = c.call("echo", "{\"node\":\"ECHOSCP@127.0.0.1:" + echo.port() + "\"}");
      assertThat(r.at("/result/isError").asBoolean()).as(r.toString()).isFalse();
      assertThat(r.at("/result/structuredContent/command").asText()).isEqualTo("echo");
      ContractAssertions.assertValid("echo", r.at("/result/structuredContent"));
    }

    Path file = TestDicom.ct().charset("ISO_IR 192").patient("张^三", "P123").write(home.resolve("data/a.dcm"));
    JsonNode dump = c.call("dump", "{\"paths\":[\"" + j(file) + "\"]}");
    JsonNode dataset = dump.at("/result/structuredContent/result/dataset");
    assertThat(element(dataset, "PatientName").path("values").get(0).asText()).isEqualTo("***");
    assertThat(element(dataset, "PatientID").path("values").get(0).asText()).isEqualTo("***");
    assertThat(dump.at("/result/_meta/dcmknife~1masked").asBoolean()).isTrue();
    assertThat(dump.at("/result/content/0/text").asText()).doesNotContain("张^三", "P123");

    JsonNode outside = c.call("dump", "{\"paths\":[\"" + j(recv) + "\"]}");
    assertThat(outside.at("/result/structuredContent/error/code").asText()).isEqualTo("INVALID_ARGUMENT");

    int port = receiver();
    for (int i = 0; i < 20; i++) {
      TestDicom.ct().write(home.resolve("data/in20/f" + i + ".dcm"));
    }
    c.send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"store\",\"arguments\":"
        + "{\"node\":\"RECV@127.0.0.1:" + port + "\",\"paths\":[\"" + j(home.resolve("data/in20")) + "\"]},"
        + "\"_meta\":{\"progressToken\":\"p1\"}}}");
    JsonNode progress = c.next(m -> "notifications/progress".equals(m.path("method").asText()), 60);
    assertThat(progress.at("/params/progressToken").asText()).isEqualTo("p1");
    assertThat(progress.at("/params/progress").asDouble()).isPositive();
    JsonNode stored = c.response(1);
    assertThat(stored.at("/result/isError").asBoolean()).as(stored.toString()).isFalse();
    assertThat(stored.at("/result/structuredContent/result/succeeded").asInt()).isEqualTo(20);
    ContractAssertions.assertValid("store", stored.at("/result/structuredContent"));

    for (int i = 0; i < 500; i++) {
      TestDicom.ct().write(home.resolve("data/in500/f" + i + ".dcm"));
    }
    c.send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"store\",\"arguments\":"
        + "{\"node\":\"RECV@127.0.0.1:" + port + "\",\"paths\":[\"" + j(home.resolve("data/in500")) + "\"]},"
        + "\"_meta\":{\"progressToken\":\"p2\"}}}");
    c.next(m -> "notifications/progress".equals(m.path("method").asText())
        && "p2".equals(m.at("/params/progressToken").asText()), 60);
    c.send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":2}}");
    long t0 = System.nanoTime();
    c.request("ping", "{}");
    assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0)).isLessThan(2);
    JsonNode version = c.call("version", "{}");
    assertThat(version.at("/result/structuredContent/ok").asBoolean()).isTrue();
    assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0)).isLessThan(20);
    assertThat(received()).isLessThan(520);
    assertThat(c.rawLines).noneMatch(l -> l.contains("\"id\":2,") && !l.contains("\"method\""));

    c.stdin.close();
    assertThat(c.process.waitFor(10, TimeUnit.SECONDS)).isTrue();
    assertThat(c.process.exitValue()).isZero();
    assertAllLinesAreJsonRpc(c);
  }

  @Test
  void allowPhiDoesNotMask() throws Exception {
    Client c = start("--allow-phi");
    c.initialize(false);
    Path file = TestDicom.ct().charset("ISO_IR 192").patient("张^三", "P123").write(home.resolve("data/a.dcm"));
    JsonNode dump = c.call("dump", "{\"paths\":[\"" + j(file) + "\"]}");
    JsonNode dataset = dump.at("/result/structuredContent/result/dataset");
    assertThat(element(dataset, "PatientName").path("values").get(0).asText()).isEqualTo("张^三");
    assertThat(dump.at("/result").has("_meta")).isFalse();
  }

  private JsonNode storeToProduction(Client c, int port) throws Exception {
    TestDicom.ct().write(home.resolve("data/prod/a.dcm"));
    CliHarness.withHome(home).run("node", "add", "prod", "RECV@127.0.0.1:" + port, "--production");
    c.send("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"store\",\"arguments\":"
        + "{\"node\":\"RECV@127.0.0.1:" + port + "\",\"paths\":[\"" + j(home.resolve("data/prod")) + "\"]}}}");
    return c.next(m -> m.has("method") || m.path("id").asInt(-1) == 7, 60);
  }

  @Test
  void productionStoreAcceptedThroughElicitation() throws Exception {
    Client c = start();
    c.initialize(true);
    int port = receiver();
    JsonNode ask = storeToProduction(c, port);
    assertThat(ask.path("method").asText()).isEqualTo("elicitation/create");
    assertThat(ask.at("/params/message").asText()).contains("prod");
    c.send("{\"jsonrpc\":\"2.0\",\"id\":" + ask.path("id") + ",\"result\":{\"action\":\"accept\","
        + "\"content\":{\"confirm\":true}}}");
    JsonNode r = c.response(7);
    assertThat(r.at("/result/isError").asBoolean()).as(r.toString()).isFalse();
    assertThat(received()).isEqualTo(1);
  }

  @Test
  void productionStoreDeclinedThroughElicitation() throws Exception {
    Client c = start();
    c.initialize(true);
    int port = receiver();
    JsonNode ask = storeToProduction(c, port);
    c.send("{\"jsonrpc\":\"2.0\",\"id\":" + ask.path("id") + ",\"result\":{\"action\":\"decline\"}}");
    JsonNode r = c.response(7);
    assertThat(r.at("/result/isError").asBoolean()).isTrue();
    assertThat(r.at("/result/structuredContent/error/code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
    assertThat(received()).isZero();
  }

  @Test
  void productionStoreWithoutElicitationReturnsError() throws Exception {
    Client c = start();
    c.initialize(false);
    int port = receiver();
    JsonNode r = storeToProduction(c, port);
    assertThat(r.path("id").asInt()).isEqualTo(7);
    assertThat(r.at("/result/structuredContent/error/code").asText()).isEqualTo("CONFIRMATION_REQUIRED");
    assertThat(r.at("/result/structuredContent/error/message").asText()).contains("命令行");
    assertThat(received()).isZero();
  }

  @Test
  void backgroundScpStartStatusStopAndEofStopsIt() throws Exception {
    Client c = start();
    c.initialize(false);
    JsonNode started = c.call("scp_store_start", "{\"port\":\"0\",\"bind\":\"127.0.0.1\",\"dir\":\""
        + j(home.resolve("data/recv")) + "\"}");
    int port = started.at("/result/structuredContent/port").asInt();
    assertThat(port).as(started.toString()).isPositive();
    Path f = TestDicom.ct().write(recv.resolve("x.dcm"));
    io.dcmknife.testing.TestSender.send(port, "DCMKNIFE", "MOD", f);
    JsonNode stopped = c.call("scp_store_stop", "{}");
    assertThat(stopped.at("/result/structuredContent/result/filesStored").asInt()).isEqualTo(1);
    c.call("scp_store_start", "{\"port\":\"0\",\"bind\":\"127.0.0.1\",\"dir\":\""
        + j(home.resolve("data/recv")) + "\"}");
    c.stdin.close();
    assertThat(c.process.waitFor(15, TimeUnit.SECONDS)).isTrue();
    assertThat(c.process.exitValue()).isZero();
    assertAllLinesAreJsonRpc(c);
  }
}
