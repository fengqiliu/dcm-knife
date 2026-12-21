package io.dcmknife.cli.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dcmknife.cli.CliHarness;
import io.dcmknife.cli.ContractAssertions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestHl7;
import io.dcmknife.testing.TestSender;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BackgroundServicesTest {
  private static final ObjectMapper M = new ObjectMapper();

  @TempDir Path home;
  @TempDir Path outside;
  private CommandTools tools;

  @BeforeEach
  void setUp() {
    tools = new CommandTools(home, List.of(), false, new PrintStream(OutputStream.nullOutputStream()));
  }

  @AfterEach
  void tearDown() {
    tools.close();
  }

  private ToolResult call(String tool, String json) throws Exception {
    return tools.call(tool, M.readTree(json), CommandToolsTest.ctx());
  }

  /** 结构化结果必须符合该工具在 tools/list 中声明的 outputSchema。 */
  private void assertMatchesOutputSchema(String tool, ToolResult r) {
    JsonNode schema = tools.list().stream().filter(t -> t.path("name").asText().equals(tool)).findFirst()
        .orElseThrow().path("outputSchema");
    var validator = com.networknt.schema.SchemaRegistry
        .withDefaultDialect(com.networknt.schema.SpecificationVersion.DRAFT_2020_12).getSchema(schema);
    assertThat(validator.validate(r.structured())).as(tool + "：" + r.structured()).isEmpty();
  }

  private String storeArgs() {
    return "{\"port\":\"0\",\"bind\":\"127.0.0.1\",\"dir\":\"" + CommandToolsTest.json(home.resolve("data/recv"))
        + "\"}";
  }

  private JsonNode awaitEvents(String tool, String event, int count) throws Exception {
    long deadline = System.nanoTime() + 20_000_000_000L;
    JsonNode status;
    do {
      status = call(tool, "{}").structured();
      long n = 0;
      for (JsonNode e : status.path("events")) {
        if (event.equals(e.path("event").asText())) {
          n++;
        }
      }
      if (n >= count) {
        return status;
      }
      Thread.sleep(50);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("未等到 " + count + " 个 " + event + "：" + status);
  }

  @Test
  void listsThreeToolsPerService() {
    Map<String, JsonNode> byName = tools.list().stream()
        .collect(Collectors.toMap(t -> t.path("name").asText(), t -> t));
    for (String type : List.of("store", "mwl", "qr", "hl7")) {
      for (String action : List.of("start", "status", "stop")) {
        assertThat(byName).containsKey("scp_" + type + "_" + action);
      }
    }
    assertThat(byName.get("scp_store_start").at("/inputSchema/properties/dir/type").asText()).isEqualTo("string");
    assertThat(byName.get("scp_store_start").at("/inputSchema/properties").has("format")).isFalse();
    assertThat(byName.get("scp_store_status").at("/inputSchema/properties").isEmpty()).isTrue();
  }

  @Test
  void storeStartSendStatusStop() throws Exception {
    ToolResult started = call("scp_store_start", storeArgs());
    assertThat(started.isError()).as(started.structured().toString()).isFalse();
    assertThat(started.structured().path("running").asBoolean()).isTrue();
    assertMatchesOutputSchema("scp_store_start", started);
    int port = started.structured().path("port").asInt();
    assertThat(port).isPositive();

    ToolResult again = call("scp_store_start", storeArgs());
    assertThat(again.isError()).isTrue();
    assertThat(again.structured().path("running").asBoolean()).as("running 反映已运行的实例，本次启动失败").isTrue();
    assertThat(again.structured().at("/result/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
    assertThat(again.structured().at("/result/error/message").asText()).contains("已在运行");
    assertMatchesOutputSchema("scp_store_start", again);
    ToolResult badStatus = call("scp_store_status", "{\"x\":1}");
    assertThat(badStatus.isError()).isTrue();
    assertMatchesOutputSchema("scp_store_status", badStatus);

    Path a = TestDicom.ct().patient("张^三", "PID-1").write(outside.resolve("a.dcm"));
    Path b = TestDicom.ct().patient("张^三", "PID-1").write(outside.resolve("b.dcm"));
    assertThat(TestSender.send(port, "DCMKNIFE", "MODALITY", a, b)).isZero();

    JsonNode status = awaitEvents("scp_store_status", "file_stored", 2);
    assertThat(status.path("running").asBoolean()).isTrue();
    assertThat(status.path("truncated").asBoolean()).isFalse();
    // 收图路径按患者 ID 分目录：该级目录名同样遮蔽
    status.path("events").forEach(e -> {
      if (e.path("event").asText().equals("file_stored")) {
        assertThat(e.path("patientId").asText()).isEqualTo("***");
        assertThat(e.path("path").asText()).doesNotContain("PID-1").contains("***");
      }
    });
    assertThat(status.toString()).doesNotContain("PID-1");
    // 事件在接收时就已遮蔽，status 仍须在 _meta 中告知
    ToolResult statusResult = call("scp_store_status", "{}");
    assertThat(statusResult.meta()).as("status 的 _meta").isNotNull();
    assertThat(statusResult.meta().path("dcmknife/masked").asBoolean()).isTrue();

    ToolResult stopped = call("scp_store_stop", "{}");
    assertThat(stopped.isError()).as(stopped.structured().toString()).isFalse();
    assertThat(stopped.structured().at("/result/filesStored").asInt()).isEqualTo(2);
    assertThat(stopped.structured().at("/result/exitReason").asText()).isEqualTo("INTERRUPTED");
    ContractAssertions.assertValid("scp", stopped.structured());

    JsonNode after = call("scp_store_status", "{}").structured();
    assertThat(after.path("running").asBoolean()).isFalse();
    assertThat(after.at("/result/result/filesStored").asInt()).isEqualTo(2);
    assertThat(call("scp_store_stop", "{}").isError()).isTrue();
  }

  @Test
  void eventBufferKeepsLast200() throws Exception {
    int port = call("scp_store_start", storeArgs()).structured().path("port").asInt();
    Path[] files = new Path[205];
    for (int i = 0; i < files.length; i++) {
      files[i] = TestDicom.ct().write(outside.resolve("f" + i + ".dcm"));
    }
    for (int i = 0; i < files.length; i += 50) {
      // 每个文件提议一个表示上下文，分批发送避免超过 128 个
      TestSender.send(port, "DCMKNIFE", "MODALITY",
          java.util.Arrays.copyOfRange(files, i, Math.min(files.length, i + 50)));
    }
    long deadline = System.nanoTime() + 30_000_000_000L;
    JsonNode status = call("scp_store_status", "{}").structured();
    while (!status.path("truncated").asBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(50);
      status = call("scp_store_status", "{}").structured();
    }
    assertThat(status.path("truncated").asBoolean()).isTrue();
    assertThat(status.path("events").size()).isEqualTo(200);
  }

  @Test
  void startRejectsDirectoryOutsideRoots() throws Exception {
    ToolResult r = call("scp_store_start", "{\"port\":\"0\",\"bind\":\"127.0.0.1\",\"dir\":\""
        + CommandToolsTest.json(outside) + "\"}");
    assertThat(r.isError()).isTrue();
    assertThat(r.structured().path("running").asBoolean(true)).isFalse();
    assertThat(r.structured().at("/result/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
    assertMatchesOutputSchema("scp_store_start", r);
    ToolResult badArgs = call("scp_store_start", "{\"nope\":\"1\"}");
    assertThat(badArgs.isError()).isTrue();
    assertMatchesOutputSchema("scp_store_start", badArgs);
    assertThat(call("scp_store_status", "{}").structured().path("running").asBoolean()).isFalse();
  }

  @Test
  void mppsDirOutsideRootIsRejected() throws Exception {
    CliHarness.withHome(home).run("scp", "mwl", "--init-sample");
    ToolResult r = call("scp_mwl_start", "{\"port\":\"0\",\"bind\":\"127.0.0.1\",\"mpps_dir\":\""
        + CommandToolsTest.json(outside.resolve("mpps")) + "\"}");
    assertThat(r.isError()).isTrue();
    assertThat(r.structured().at("/result/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
    assertThat(r.structured().at("/result/error/message").asText()).contains("允许");
    assertThat(call("scp_mwl_status", "{}").structured().path("running").asBoolean()).isFalse();
  }

  @Test
  void stopWaitGrowsWithCommitDelay() throws Exception {
    assertThat(BackgroundServices.stopWaitSeconds(M.readTree("{}"))).isEqualTo(30);
    assertThat(BackgroundServices.stopWaitSeconds(M.readTree("{\"commit_delay\":\"20\"}"))).isEqualTo(50);
    assertThat(BackgroundServices.stopWaitSeconds(M.readTree("{\"commit_delay\":7}"))).isEqualTo(37);
    assertThat(BackgroundServices.stopWaitSeconds(M.readTree("{\"commit_delay\":\"x\"}"))).isEqualTo(30);
  }

  @Test
  void startFailureIsReturnedAsTheCommandError() throws Exception {
    try (var socket = new java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))) {
      ToolResult r = call("scp_store_start", "{\"port\":\"" + socket.getLocalPort()
          + "\",\"bind\":\"127.0.0.1\",\"dir\":\"" + CommandToolsTest.json(home.resolve("data/recv")) + "\"}");
      assertThat(r.isError()).isTrue();
      assertThat(r.structured().path("running").asBoolean(true)).isFalse();
      assertThat(r.structured().at("/result/error/code").asText()).isEqualTo("PORT_IN_USE");
      assertMatchesOutputSchema("scp_store_start", r);
    }
  }

  @Test
  void closeAllStopsEveryService() throws Exception {
    CliHarness.withHome(home).run("scp", "mwl", "--init-sample");
    assertThat(call("scp_store_start", storeArgs()).isError()).isFalse();
    ToolResult mwl = call("scp_mwl_start", "{\"port\":\"0\",\"bind\":\"127.0.0.1\"}");
    assertThat(mwl.isError()).as(mwl.structured().toString()).isFalse();
    tools.close();
    assertThat(call("scp_store_status", "{}").structured().path("running").asBoolean()).isFalse();
    assertThat(call("scp_mwl_status", "{}").structured().path("running").asBoolean()).isFalse();
  }

  @Test
  void hl7ReceiverRunsInTheBackground() throws Exception {
    ToolResult started = call("scp_hl7_start", "{\"port\":\"0\",\"bind\":\"127.0.0.1\"}");
    assertThat(started.isError()).as(started.structured().toString()).isFalse();
    assertMatchesOutputSchema("scp_hl7_start", started);
    int port = started.structured().path("port").asInt();
    Path file = java.nio.file.Files.writeString(outside.resolve("a.hl7"),
        TestHl7.order("C1", "UNICODE UTF-8", "张三"));
    assertThat(io.dcmknife.cli.CliHarness.run("hl7", "send", "127.0.0.1:" + port, file.toString()).exitCode())
        .isZero();
    JsonNode status = awaitEvents("scp_hl7_status", "hl7_received", 1);
    assertThat(status.toString()).contains("ORM^O01").doesNotContain("张三", TestHl7.PATIENT_ID);
    assertThat(tools.concurrent("scp_hl7_status")).isTrue();
    ToolResult stopped = call("scp_hl7_stop", "{}");
    assertThat(stopped.structured().at("/result/filesStored").asInt()).isEqualTo(1);
    ContractAssertions.assertValid("scp", stopped.structured());
  }

  @Test
  void hl7DirectoryOutsideRootIsRejected() throws Exception {
    ToolResult r = call("scp_hl7_start", "{\"port\":\"0\",\"bind\":\"127.0.0.1\",\"dir\":\""
        + CommandToolsTest.json(outside.resolve("hl7")) + "\"}");
    assertThat(r.isError()).isTrue();
    assertThat(outside.resolve("hl7")).doesNotExist();
  }
}
