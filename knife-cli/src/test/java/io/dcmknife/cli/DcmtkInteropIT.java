package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestDicom;
import io.dcmknife.testing.TestScp;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/**
 * 与 DCMTK 的互通测试（手动执行，默认不运行）。
 *
 * <p>只在设置了环境变量 {@code DCMTK_BIN}（DCMTK 的 bin 目录）时运行：
 * <pre>
 * set DCMTK_BIN=C:\dcmtk\bin
 * mvn -q -pl knife-cli -am verify -Pinterop -Dit.test=DcmtkInteropIT
 * </pre>
 * 场景 5 还需要 {@code DCMTK_WLM_DIR}：wlmscpfs 的 worklist 数据目录（其下有以被叫 AE 命名的子目录
 * {@code DCMKNIFE/}，里面放 .wl 文件）；没有设置就跳过该场景。
 */
@Tag("interop")
@EnabledIfEnvironmentVariable(named = "DCMTK_BIN", matches = ".+")
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DcmtkInteropIT {
  private static final Duration TOOL_TIMEOUT = Duration.ofSeconds(60);

  private static Path tool(String name) {
    Path bin = Path.of(System.getenv("DCMTK_BIN"));
    Path exe = bin.resolve(name + ".exe");
    return Files.exists(exe) ? exe : bin.resolve(name);
  }

  /** 运行一个 DCMTK 命令行工具并等它退出，返回退出码和合并后的输出。 */
  private record ToolRun(int exitCode, String output) {}

  private static ToolRun runTool(String name, String... args) throws Exception {
    Process p = startTool(name, args);
    if (!p.waitFor(TOOL_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
      p.destroyForcibly();
      throw new AssertionError(name + " 超时未退出");
    }
    return new ToolRun(p.exitValue(), new String(p.getInputStream().readAllBytes()));
  }

  private static Process startTool(String name, String... args) throws IOException {
    List<String> cmd = new ArrayList<>();
    cmd.add(tool(name).toString());
    cmd.addAll(List.of(args));
    return new ProcessBuilder(cmd).redirectErrorStream(true).start();
  }

  private static void awaitListening(int port, Process owner) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (System.nanoTime() < deadline) {
      if (!owner.isAlive()) {
        throw new AssertionError("DCMTK 服务进程提前退出：" + new String(owner.getInputStream().readAllBytes()));
      }
      try (Socket s = new Socket()) {
        s.connect(new InetSocketAddress("127.0.0.1", port), 200);
        return;
      } catch (IOException notYet) {
        Thread.sleep(100);
      }
    }
    throw new AssertionError("等不到 DCMTK 服务监听端口 " + port);
  }

  private static long countDcm(Path dir) throws IOException {
    if (!Files.isDirectory(dir)) {
      return 0;
    }
    try (Stream<Path> files = Files.walk(dir)) {
      return files.filter(Files::isRegularFile).count();
    }
  }

  /** 场景 1：DCMTK echoscu 连我们的 scp store。 */
  @Test
  void echoscuToOurScpStore(@TempDir Path d) throws Exception {
    var proc = CliHarness.withTempHome().runAsync("scp", "store", "--port", "0", "--bind", "127.0.0.1",
        "--max-associations", "1", "--format", "jsonl", "--dir", d.resolve("recv").toString());
    int port = proc.awaitEvent("scp_started").path("port").asInt();

    ToolRun echo = runTool("echoscu", "-aet", "ECHOSCU", "-aec", "DCMKNIFE", "127.0.0.1", String.valueOf(port));
    assertThat(echo.exitCode()).as(echo.output()).isZero();
    assertThat(proc.await(Duration.ofSeconds(20)).exitCode()).isZero();
  }

  /** 场景 2：DCMTK storescu 向我们的 scp store 发一个 CT 文件。 */
  @Test
  void storescuToOurScpStore(@TempDir Path d) throws Exception {
    Path ct = TestDicom.ct().patient("INTEROP^CT", "IOP001").write(d.resolve("ct.dcm"));
    Path recv = d.resolve("recv");
    var proc = CliHarness.withTempHome().runAsync("scp", "store", "--port", "0", "--bind", "127.0.0.1",
        "--max-files", "1", "--format", "jsonl", "--dir", recv.toString());
    int port = proc.awaitEvent("scp_started").path("port").asInt();

    ToolRun send = runTool("storescu", "-aet", "STORESCU", "-aec", "DCMKNIFE", "127.0.0.1",
        String.valueOf(port), ct.toString());
    assertThat(send.exitCode()).as(send.output()).isZero();
    var r = proc.await(Duration.ofSeconds(20));
    assertThat(r.exitCode()).isZero();
    assertThat(r.lastJsonLine().at("/result/filesStored").asInt()).isEqualTo(1);
    assertThat(countDcm(recv)).isEqualTo(1);
  }

  /** 场景 3：我们的 store 向 DCMTK storescp 发送。 */
  @Test
  void ourStoreToStorescp(@TempDir Path d) throws Exception {
    Path ct = TestDicom.ct().patient("INTEROP^CT", "IOP002").write(d.resolve("ct.dcm"));
    Path recv = Files.createDirectory(d.resolve("recv"));
    int port = TestScp.freePort();
    Process scp = startTool("storescp", "-aet", "DEST", "-od", recv.toString(), String.valueOf(port));
    try {
      awaitListening(port, scp);
      var r = CliHarness.run("store", "DEST@127.0.0.1:" + port, ct.toString(), "--format", "json");
      assertThat(r.exitCode()).as(r.stdout() + r.stderr()).isZero();
      assertThat(r.stdoutJson().at("/result/succeeded").asInt()).isEqualTo(1);
      assertThat(countDcm(recv)).isEqualTo(1);
    } finally {
      scp.destroy();
    }
  }

  /** 场景 4：DCMTK findscu -W 查询我们的 scp mwl，能看到中文姓名。 */
  @Test
  void findscuWorklistAgainstOurScpMwl(@TempDir Path d) throws Exception {
    var home = CliHarness.withHome(d.resolve("home"));
    assertThat(home.run("scp", "mwl", "--init-sample").exitCode()).isZero();
    var proc = home.runAsync("scp", "mwl", "--port", "0", "--bind", "127.0.0.1", "--max-associations", "1",
        "--format", "jsonl");
    int port = proc.awaitEvent("scp_started").path("port").asInt();

    Path rsp = Files.createDirectory(d.resolve("rsp"));
    ToolRun find = runTool("findscu", "-W", "-aet", "FINDSCU", "-aec", "DCMKNIFE", "-X", "-od", rsp.toString(),
        "-k", "(0008,0005)", "-k", "(0010,0010)=*", "-k", "(0040,0100)[0].(0008,0060)",
        "127.0.0.1", String.valueOf(port));
    assertThat(find.exitCode()).as(find.output()).isZero();

    List<String> names = new ArrayList<>();
    try (Stream<Path> files = Files.list(rsp)) {
      for (Path f : files.toList()) {
        names.add(TestDicom.read(f).getString(org.dcm4che3.data.Tag.PatientName));
      }
    }
    assertThat(names).as("findscu 收到的姓名").anyMatch(n -> n != null && n.contains("张"));
    assertThat(proc.await(Duration.ofSeconds(20)).exitCode()).isZero();
  }

  /** 场景 5：我们的 find --level MWL 查询 DCMTK wlmscpfs；没有现成的 worklist 文件就跳过。 */
  @Test
  void ourFindMwlAgainstWlmscpfs() throws Exception {
    String wlmDir = System.getenv("DCMTK_WLM_DIR");
    Assumptions.assumeTrue(wlmDir != null && !wlmDir.isBlank(), "未设置 DCMTK_WLM_DIR，跳过场景 5");
    int port = TestScp.freePort();
    Process wlm = startTool("wlmscpfs", "-dfp", wlmDir, String.valueOf(port));
    try {
      awaitListening(port, wlm);
      var r = CliHarness.run("find", "DCMKNIFE@127.0.0.1:" + port, "--level", "MWL", "-k", "PatientName=*",
          "--format", "json");
      assertThat(r.exitCode()).as(r.stdout() + r.stderr()).isZero();
      assertThat(r.stdoutJson().at("/result/count").asInt()).isPositive();
    } finally {
      wlm.destroy();
    }
  }
}
