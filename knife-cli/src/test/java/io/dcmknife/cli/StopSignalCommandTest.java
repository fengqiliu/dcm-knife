package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.scp.StorageScp;
import io.dcmknife.core.scp.StorageScpOptions;
import io.dcmknife.testing.TestDicom;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 进程内调用方通过 {@link Main#run(String[], PrintStream, PrintStream, StopSignal)} 停止长时间运行的命令。 */
class StopSignalCommandTest {
  @TempDir Path d;

  /** 在后台线程运行命令，可以等待事件并停止。 */
  private static final class Running {
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    final ByteArrayOutputStream err = new ByteArrayOutputStream();
    final StopSignal stop = new StopSignal();
    final CompletableFuture<Integer> exit;

    Running(String... args) {
      var o = new PrintStream(out, true, StandardCharsets.UTF_8);
      var e = new PrintStream(err, true, StandardCharsets.UTF_8);
      exit = CompletableFuture.supplyAsync(() -> Main.run(args, o, e, stop));
    }

    void awaitEvent(String event) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (System.nanoTime() < deadline && !exit.isDone()) {
        if (lines().stream().anyMatch(l -> event.equals(l.path("event").asText()))) {
          return;
        }
        Thread.sleep(5);
      }
      throw new AssertionError("未等到事件 " + event + "：" + out.toString(StandardCharsets.UTF_8)
          + err.toString(StandardCharsets.UTF_8));
    }

    List<JsonNode> lines() {
      String text = out.toString(StandardCharsets.UTF_8);
      int last = text.lastIndexOf('\n');
      return last < 0 ? List.of() : CliHarness.parseLines(text.substring(0, last + 1));
    }

    JsonNode result(int seconds) throws Exception {
      exit.get(seconds, TimeUnit.SECONDS);
      var all = lines();
      return all.get(all.size() - 1);
    }
  }

  private static Path cts(Path dir, int n) {
    for (int i = 0; i < n; i++) {
      TestDicom.ct().write(dir.resolve("f" + i + ".dcm"));
    }
    return dir;
  }

  @Test
  void storeStopsAfterCurrentFileAndCanResume() throws Exception {
    Path in = cts(d.resolve("in"), 500);
    var scp = new StorageScp(new StorageScpOptions("RECV", "127.0.0.1", 0, d.resolve("recv"), Set.of(), Set.of(),
        Set.of(), null), e -> { }, null);
    scp.start();
    try {
      String home = d.resolve("home").toString();
      String target = "RECV@127.0.0.1:" + scp.port();
      var run = new Running("store", target, in.toString(), "--format", "jsonl", "--home", home);
      run.awaitEvent("file_result");
      run.stop.stop();
      JsonNode stopped = run.result(30);
      assertThat(stopped.at("/result/succeeded").asInt()).isLessThan(500);
      assertThat(stopped.at("/result/notSent").asInt()).isPositive();
      assertThat(stopped.at("/error/code").asText()).isEqualTo("PARTIAL_FAILURE");

      var out = new ByteArrayOutputStream();
      int code = Main.run(new String[] {"store", target, "--resume", stopped.at("/result/jobId").asText(),
          "--format", "json", "--home", home}, new PrintStream(out, true, StandardCharsets.UTF_8),
          new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
      assertThat(code).isZero();
      assertThat(stopped.at("/result/succeeded").asInt()
          + CliHarness.MAPPER.readTree(out.toString(StandardCharsets.UTF_8)).at("/result/succeeded").asInt())
          .isEqualTo(500);
    } finally {
      scp.stop();
    }
  }

  @Test
  void scpStoreStopsWithInterruptedSummary() throws Exception {
    var run = new Running("scp", "store", "--port", "0", "--bind", "127.0.0.1", "--format", "jsonl",
        "--dir", d.resolve("recv").toString(), "--home", d.resolve("home").toString());
    run.awaitEvent("scp_started");
    long start = System.nanoTime();
    run.stop.stop();
    JsonNode summary = run.result(5);
    assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)).isLessThan(5);
    assertThat(summary.at("/result/exitReason").asText()).isEqualTo("INTERRUPTED");
  }

  @Test
  void stopBeforeScpStartsStillReturnsSummary() throws Exception {
    var stop = new StopSignal();
    stop.stop();
    var out = new ByteArrayOutputStream();
    int code = Main.run(new String[] {"scp", "store", "--port", "0", "--bind", "127.0.0.1", "--format", "json",
        "--dir", d.resolve("recv").toString(), "--home", d.resolve("home").toString()},
        new PrintStream(out, true, StandardCharsets.UTF_8),
        new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), stop);
    assertThat(code).isZero();
    assertThat(CliHarness.MAPPER.readTree(out.toString(StandardCharsets.UTF_8)).at("/result/exitReason").asText())
        .isEqualTo("INTERRUPTED");
  }

  @Test
  void genStopsBeforeAllFilesAreWritten() throws Exception {
    var run = new Running("gen", "--template", "builtin:CT", "--studies", "2", "--series", "5",
        "--instances", "100", "-o", d.resolve("gen").toString(), "--format", "jsonl",
        "--home", d.resolve("home").toString());
    run.awaitEvent("file_done");
    run.stop.stop();
    JsonNode result = run.result(30);
    assertThat(result.at("/result/succeeded").asInt()).isLessThan(1000);
  }

  /** 停止后 dump、charset check 不再读取新文件（停止先于开始时一个也不读），结果为 STOPPED。 */
  @ParameterizedTest
  @ValueSource(strings = {"json", "jsonl"})
  void dumpAndCharsetCheckStopBeforeTheNextFile(String format) throws Exception {
    Path in = cts(d.resolve("in"), 3);
    for (List<String> command : List.of(List.of("dump"), List.of("charset", "check"))) {
      var stop = new StopSignal();
      stop.stop();
      var out = new ByteArrayOutputStream();
      List<String> args = new java.util.ArrayList<>(command);
      args.addAll(List.of(in.toString(), "--format", format, "--home", d.resolve("home").toString()));
      int code = Main.run(args.toArray(String[]::new), new PrintStream(out, true, StandardCharsets.UTF_8),
          new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), stop);
      List<JsonNode> lines = CliHarness.parseLines(out.toString(StandardCharsets.UTF_8));
      JsonNode result = lines.get(lines.size() - 1);
      assertThat(code).as(command + " " + result).isEqualTo(1);
      assertThat(result.at("/error/code").asText()).isEqualTo("STOPPED");
      assertThat(result.at("/result/total").asInt()).isZero();
      assertThat(lines.stream().filter(l -> l.path("event").asText().startsWith("file"))).isEmpty();
    }
  }
}
