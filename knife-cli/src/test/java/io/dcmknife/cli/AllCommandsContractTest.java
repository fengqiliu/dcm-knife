package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.hl7.Hl7Receiver;
import io.dcmknife.core.hl7.Hl7ReceiverOptions;
import io.dcmknife.core.mwl.MwlScp;
import io.dcmknife.core.mwl.MwlScpOptions;
import io.dcmknife.core.mwl.WorklistSource;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestHl7;
import io.dcmknife.testing.TestRetrieveScp;
import io.dcmknife.testing.TestScp;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * 全量契约测试：每个命令至少一次成功、一次失败，stdout 只能是 JSON，并且符合 schema；
 * 有事件流的命令另跑 jsonl 模式，逐行校验事件。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class AllCommandsContractTest {
  /**
   * 一次调用。{@code command} 是 result schema 的名字（顶层命令名）；{@code eventSchema} 非空表示 jsonl 模式，
   * 并给出事件 schema 名字。
   */
  record Invocation(String label, String command, List<String> args, String eventSchema, int expectedExit) {
    boolean jsonl() {
      return eventSchema != null;
    }

    @Override
    public String toString() {
      return label;
    }
  }

  @TempDir static Path t;
  private static CliHarness.Session h;
  private static TestScp echo;
  private static MwlScp mwl;
  private static StorageScp recv;
  private static StorageScp rejecting;
  private static TestRetrieveScp pacs;
  private static StorageScp moveDest;
  private static Hl7Receiver hl7;
  private static Path dicomDir;

  @BeforeAll
  static void startPeers() throws IOException {
    h = CliHarness.withHome(t.resolve("home"));
    echo = TestScp.start("ECHOSCP").withEcho();
    Path worklist = t.resolve("worklist.json");
    WorklistSource.writeSample(worklist);
    mwl = new MwlScp(new MwlScpOptions("MWLSCP", "127.0.0.1", 0, worklist, Set.of(), true, t.resolve("mpps")),
        e -> { }, null);
    mwl.start();
    recv = receiver("RECV", t.resolve("recv"), null);
    Path archived = TestDicom.ct().write(t.resolve("archived.dcm"));
    assertThat(h.run("store", "RECV@127.0.0.1:" + recv.port(), archived.toString()).exitCode()).isZero();
    rejecting = receiver("REJECT", t.resolve("recv-reject"), 0xA700);
    moveDest = receiver("DEST", t.resolve("movedest"), null);

    dicomDir = t.resolve("影像 数据");
    TestDicom.ct().patient("张三", "P1").study("1.2.3.4").write(dicomDir.resolve("a.dcm"));
    TestDicom.mr().patient("李四", "P2").study("1.2.3.4").write(dicomDir.resolve("sub/b.dcm"));
    // GB18030 编码但声明为 ISO_IR 100，用于 charset
    TestDicom.writeRawText(t.resolve("gb/张三.dcm"), "ISO_IR 100", Tag.PatientName, VR.PN,
        "张三".getBytes(Charset.forName("GB18030")));
    Files.writeString(t.resolve("readme.txt"), "hi");
    Files.writeString(t.resolve("order.hl7"), TestHl7.order("C1", "UNICODE UTF-8", "张三"));
    hl7 = new Hl7Receiver(new Hl7ReceiverOptions("RIS", "127.0.0.1", 0, t.resolve("hl7"), Hl7ReceiverOptions.AckMode.AA,
        Duration.ZERO), e -> { });
    hl7.start();

    List<Path> pacsFiles = List.of(
        TestDicom.ct().patient("张三", "P1").study("1.2.3.4").write(t.resolve("pacs/f0.dcm")),
        TestDicom.ct().patient("张三", "P1").study("1.2.3.4").write(t.resolve("pacs/f1.dcm")));
    pacs = TestRetrieveScp.start("PACS", pacsFiles,
        Map.of("DEST", new Node(null, "DEST", "127.0.0.1", moveDest.port(), false, null, null)));
  }

  private static StorageScp receiver(String aet, Path dir, Integer status) {
    var scp = new StorageScp(new StorageScpOptions(aet, "127.0.0.1", 0, dir, Set.of(), Set.of(), Set.of(), status),
        e -> { }, null);
    scp.start();
    return scp;
  }

  @AfterAll
  static void stopPeers() {
    for (var s : List.of(recv, rejecting, moveDest)) {
      if (s != null) {
        s.stop();
      }
    }
    if (mwl != null) {
      mwl.stop();
    }
    if (hl7 != null) {
      hl7.stop();
    }
    if (pacs != null) {
      pacs.close();
    }
    if (echo != null) {
      echo.close();
    }
  }

  private static List<String> a(String... args) {
    return List.of(args);
  }

  private static String out(String name) {
    return t.resolve("out").resolve(name).toString();
  }

  static List<Invocation> invocations() {
    String dir = dicomDir.toString();
    String a = dicomDir.resolve("a.dcm").toString();
    String echoNode = "ECHOSCP@127.0.0.1:" + echo.port();
    String mwlNode = "MWLSCP@127.0.0.1:" + mwl.port();
    String pacsNode = "PACS@127.0.0.1:" + pacs.port();
    String emptyHome = t.resolve("empty-home").toString();
    int closed = TestScp.freePort();
    List<Invocation> l = new ArrayList<>();

    l.add(new Invocation("version ok", "version", a("version", "--format", "json"), null, 0));
    l.add(new Invocation("version bad option", "version", a("version", "--bogus", "--format", "json"), null, 2));

    l.add(new Invocation("node add ok", "node", a("node", "add", "c1", "X@127.0.0.1:104", "--format", "json"), null, 0));
    l.add(new Invocation("node list ok", "node", a("node", "list", "--format", "json"), null, 0));
    l.add(new Invocation("node rm ok", "node", a("node", "rm", "c1", "--format", "json"), null, 0));
    l.add(new Invocation("node rm unknown", "node", a("node", "rm", "nosuch", "--format", "json"), null, 2));

    l.add(new Invocation("dump ok", "dump", a("dump", a, "--format", "json"), null, 0));
    l.add(new Invocation("dump non-dicom", "dump", a("dump", t.resolve("readme.txt").toString(), "--format", "json"),
        null, 1));
    l.add(new Invocation("dump dir jsonl", "dump", a("dump", dir, "--format", "jsonl"), "dump", 0));

    l.add(new Invocation("charset check ok", "charset", a("charset", "check", dir, "--format", "json"), null, 0));
    l.add(new Invocation("charset check jsonl", "charset",
        a("charset", "check", t.resolve("gb").toString(), "--format", "jsonl"), "charset", 0));
    l.add(new Invocation("charset fix jsonl", "charset", a("charset", "fix", t.resolve("gb").toString(), "--from",
        "gb18030", "--to", "utf8", "-o", out("charset-fix"), "--format", "jsonl"), "batch", 0));
    l.add(new Invocation("charset fix missing output", "charset",
        a("charset", "fix", t.resolve("gb").toString(), "--from", "gb18030", "--to", "utf8", "--format", "json"),
        null, 2));

    l.add(new Invocation("gen ok", "gen", a("gen", "--template", "builtin:CT", "--studies", "2",
        "-o", out("gen-json"), "--format", "json"), null, 0));
    l.add(new Invocation("gen jsonl", "gen", a("gen", "--template", "builtin:US", "--count", "3",
        "-o", out("gen-jsonl"), "--format", "jsonl"), "batch", 0));
    l.add(new Invocation("gen invalid", "gen", a("gen", "--template", "builtin:BAD",
        "-o", out("gen-bad"), "--format", "json"), null, 2));
    l.add(new Invocation("edit ok", "edit",
        a("edit", dir, "--set", "PatientID=P9", "-o", out("edit-json"), "--format", "json"), null, 0));
    l.add(new Invocation("edit jsonl", "edit",
        a("edit", dir, "--set", "PatientID=P9", "-o", out("edit-jsonl"), "--format", "jsonl"), "batch", 0));
    l.add(new Invocation("edit no output", "edit", a("edit", dir, "--set", "PatientID=P9", "--format", "json"),
        null, 2));

    l.add(new Invocation("anon ok", "anon", a("anon", dir, "-o", out("anon-json"), "--format", "json"), null, 0));
    l.add(new Invocation("anon jsonl", "anon", a("anon", dir, "-o", out("anon-jsonl"), "--format", "jsonl"),
        "batch", 0));
    l.add(new Invocation("anon no output", "anon", a("anon", dir, "--format", "json"), null, 2));

    // 编解码库只在发行包中，这里覆盖缺库和参数错误；成功结果由 phase3-smoke.py --codecs 检查
    l.add(new Invocation("transcode no codec", "transcode", a("transcode", dir, "--to", "jxl-lossless",
        "-o", out("jxl"), "--format", "json"), null, 2));
    l.add(new Invocation("transcode no codec jsonl", "transcode", a("transcode", dir, "--to", "jxl-lossless",
        "-o", out("jxl"), "--format", "jsonl"), "batch", 2));
    l.add(new Invocation("transcode no output", "transcode", a("transcode", dir, "--to", "jxl-lossless",
        "--format", "json"), null, 2));

    l.add(new Invocation("echo ok", "echo", a("echo", echoNode, "--format", "json"), null, 0));
    l.add(new Invocation("echo refused", "echo", a("echo", "X@127.0.0.1:" + closed, "--connect-timeout", "2",
        "--format", "json"), null, 1));
    l.add(new Invocation("echo wrong ae", "echo", a("echo", "WRONG@127.0.0.1:" + echo.port(), "--format", "json"),
        null, 1));

    l.add(new Invocation("scp mwl init-sample", "scp",
        a("scp", "mwl", "--init-sample", "--home", emptyHome, "--format", "json"), null, 0));
    l.add(new Invocation("scp mwl missing data", "scp",
        a("scp", "mwl", "--home", t.resolve("no-data-home").toString(), "--format", "json"), null, 2));
    l.add(new Invocation("scp mwl serve jsonl", "scp", a("scp", "mwl", "--port", "0", "--bind", "127.0.0.1",
        "--idle-timeout", "1", "--home", emptyHome, "--format", "jsonl"), "scp", 0));
    l.add(new Invocation("scp store jsonl", "scp", a("scp", "store", "--port", "0", "--bind", "127.0.0.1",
        "--duration", "1", "--dir", out("scp-recv"), "--format", "jsonl"), "scp", 0));
    l.add(new Invocation("scp store json", "scp", a("scp", "store", "--port", "0", "--bind", "127.0.0.1",
        "--duration", "1", "--dir", out("scp-recv-json"), "--format", "json"), null, 0));
    l.add(new Invocation("scp qr reindex-only json", "scp", a("scp", "qr", "--reindex-only", "--dir", dir,
        "--home", t.resolve("qr-home").toString(), "--format", "json"), null, 0));
    l.add(new Invocation("scp qr serve jsonl", "scp", a("scp", "qr", "--port", "0", "--bind", "127.0.0.1",
        "--duration", "1", "--dir", dir, "--home", t.resolve("qr-home2").toString(), "--format", "jsonl"), "scp", 0));
    l.add(new Invocation("scp store bad status", "scp",
        a("scp", "store", "--respond-status", "xyz", "--format", "json"), null, 2));

    l.add(new Invocation("store ok", "store", a("store", "RECV@127.0.0.1:" + recv.port(), dir, "--format", "json"),
        null, 0));
    l.add(new Invocation("store jsonl", "store", a("store", "RECV@127.0.0.1:" + recv.port(), dir, "--format",
        "jsonl"), "store", 0));
    l.add(new Invocation("store partial failure", "store",
        a("store", "REJECT@127.0.0.1:" + rejecting.port(), a, "--format", "json"), null, 1));
    l.add(new Invocation("store resume unknown job", "store",
        a("store", "RECV@127.0.0.1:104", "--resume", "20260101-000000-abcd", "--format", "json"), null, 2));

    String archived = t.resolve("archived.dcm").toString();
    l.add(new Invocation("commit stored", "commit",
        a("commit", "RECV@127.0.0.1:" + recv.port(), archived, "--format", "json"), null, 0));
    l.add(new Invocation("commit missing", "commit",
        a("commit", "REJECT@127.0.0.1:" + rejecting.port(), archived, "--format", "json"), null, 1));
    l.add(new Invocation("mpps completed", "mpps",
        a("mpps", "MWLSCP@127.0.0.1:" + mwl.port(), archived, "--format", "json"), null, 0));
    l.add(new Invocation("mpps unsupported", "mpps",
        a("mpps", "ECHOSCP@127.0.0.1:" + echo.port(), archived, "--format", "json"), null, 1));
    l.add(new Invocation("mpps bad status", "mpps",
        a("mpps", "MWLSCP@127.0.0.1:" + mwl.port(), archived, "--status", "done", "--format", "json"), null, 2));

    String order = t.resolve("order.hl7").toString();
    l.add(new Invocation("hl7 dump ok", "hl7", a("hl7", "dump", order, "--format", "json"), null, 0));
    l.add(new Invocation("hl7 dump not hl7", "hl7",
        a("hl7", "dump", t.resolve("readme.txt").toString(), "--format", "json"), null, 1));
    l.add(new Invocation("hl7 send ok", "hl7",
        a("hl7", "send", "127.0.0.1:" + hl7.port(), order, "--format", "json"), null, 0));
    l.add(new Invocation("hl7 send refused", "hl7",
        a("hl7", "send", "127.0.0.1:" + closed, order, "--format", "json"), null, 1));
    l.add(new Invocation("scp hl7 jsonl", "scp", a("scp", "hl7", "--port", "0", "--bind", "127.0.0.1",
        "--duration", "1", "--dir", out("scp-hl7"), "--format", "jsonl"), "scp", 0));

    l.add(new Invocation("find mwl ok", "find", a("find", mwlNode, "--level", "MWL", "--format", "json"), null, 0));
    l.add(new Invocation("find unsupported sop class", "find",
        a("find", mwlNode, "--level", "STUDY", "--format", "json"), null, 1));
    l.add(new Invocation("find bad key", "find",
        a("find", mwlNode, "--level", "MWL", "-k", "Modality", "--format", "json"), null, 2));

    l.add(new Invocation("move ok", "move", a("move", pacsNode, "--dest", "DEST", "--level", "STUDY", "-k",
        "StudyInstanceUID=1.2.3.4", "--format", "json"), null, 0));
    l.add(new Invocation("move unknown destination", "move", a("move", pacsNode, "--dest", "NOPE", "--level",
        "STUDY", "-k", "StudyInstanceUID=1.2.3.4", "--format", "json"), null, 1));
    l.add(new Invocation("move no level", "move", a("move", pacsNode, "--dest", "DEST", "--format", "json"), null, 2));

    l.add(new Invocation("get ok", "get", a("get", pacsNode, "--level", "STUDY", "-k", "StudyInstanceUID=1.2.3.4",
        "-o", out("get-json"), "--format", "json"), null, 0));
    l.add(new Invocation("get jsonl", "get", a("get", pacsNode, "--level", "STUDY", "-k",
        "StudyInstanceUID=1.2.3.4", "-o", out("get-jsonl"), "--format", "jsonl"), "get", 0));
    l.add(new Invocation("get patient level", "get", a("get", pacsNode, "--level", "PATIENT", "--format", "json"),
        null, 2));
    l.add(new Invocation("get refused", "get", a("get", "X@127.0.0.1:" + closed, "--level", "STUDY", "-k",
        "StudyInstanceUID=1.2.3.4", "-o", out("get-refused"), "--connect-timeout", "2", "--format", "json"), null, 1));

    l.add(new Invocation("capabilities ok", "capabilities", a("capabilities", "--format", "json"), null, 0));
    l.add(new Invocation("capabilities bad option", "capabilities",
        a("capabilities", "--bogus", "--format", "json"), null, 2));

    l.add(new Invocation("schema ok", "schema", a("schema", "find", "--format", "json"), null, 0));
    l.add(new Invocation("schema events", "schema", a("schema", "edit", "--events", "--format", "json"), null, 0));
    l.add(new Invocation("schema charset fix events", "schema",
        a("schema", "charset", "fix", "--events", "--format", "json"), null, 0));
    l.add(new Invocation("schema list", "schema", a("schema", "--list", "--format", "json"), null, 0));
    l.add(new Invocation("schema unknown", "schema", a("schema", "nosuch", "--format", "json"), null, 2));
    l.add(new Invocation("ui invalid port", "ui", a("ui", "--no-open", "--port", "-1", "--format", "json"), null, 2));
    l.add(new Invocation("mcp missing root", "mcp", a("mcp", "--root", out("no-such-root"), "--format", "json"),
        null, 2));
    return l;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invocations")
  void outputMatchesSchemaAndStdoutIsPureJson(Invocation inv) {
    var r = h.run(inv.args().toArray(String[]::new));
    assertThat(r.exitCode()).as("退出码。stdout:\n%s\nstderr:\n%s", r.stdout(), r.stderr())
        .isEqualTo(inv.expectedExit());
    // stdoutJson / stdoutJsonLines 会在 stdout 混入非 JSON 内容时失败
    JsonNode envelope = inv.jsonl() ? r.lastJsonLine() : r.stdoutJson();
    if (inv.jsonl()) {
      var lines = r.stdoutJsonLines();
      assertThat(envelope.path("event").asText()).isEqualTo("result");
      lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid(inv.eventSchema(), l));
    }
    assertThat(envelope.path("command").asText()).isEqualTo(inv.command());
    assertThat(envelope.path("ok").asBoolean()).isEqualTo(inv.expectedExit() == 0);
    if (inv.expectedExit() == 0) {
      ContractAssertions.assertValid(inv.command(), envelope);
    } else {
      ContractAssertions.assertEnvelopeValid(envelope);
      if (envelope.has("result")) {
        ContractAssertions.assertValid(inv.command(), envelope);
      }
      assertThat(envelope.at("/error/code").asText()).isNotBlank();
      assertThat(envelope.at("/error/hint").asText()).isNotBlank();
    }
  }

  @Test
  void everyCommandHasSuccessAndFailureInvocations() {
    var caps = CliHarness.run("capabilities", "--format", "json").stdoutJson();
    var commands = new TreeSet<String>();
    caps.at("/result/commands").forEach(c -> commands.add(c.path("name").asText()));
    assertThat(commands).isNotEmpty();
    var invocations = invocations();
    for (String c : commands) {
      // ui 和 mcp 是长期运行的命令：UiCommandTest、McpIT 在独立生命周期内验证成功契约。
      // transcode 需要发行包中的编解码库：成功结果由 phase3-smoke.py --codecs 验证，schema 见 TranscodeCommandTest。
      if (!"ui".equals(c) && !"mcp".equals(c) && !"transcode".equals(c)) {
        assertThat(invocations).as("命令 %s 的成功调用", c)
            .anyMatch(i -> i.command().equals(c) && i.expectedExit() == 0);
      }
      assertThat(invocations).as("命令 %s 的失败调用", c)
          .anyMatch(i -> i.command().equals(c) && i.expectedExit() != 0);
    }
    // 有 jsonl 事件流的命令都要有 jsonl 调用
    caps.at("/result/commands").forEach(c -> {
      boolean jsonl = c.path("formats").toString().contains("jsonl");
      if (jsonl) {
        assertThat(invocations).as("命令 %s 的 jsonl 调用", c.path("name").asText())
            .anyMatch(i -> i.command().equals(c.path("name").asText()) && i.jsonl());
      }
    });
  }
}
