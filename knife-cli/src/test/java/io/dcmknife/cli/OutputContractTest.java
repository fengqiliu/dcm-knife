package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.dcmknife.cli.logging.LoggingSetup;
import io.dcmknife.cli.output.Format;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.result.KnifeWarning;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

class OutputContractTest {

  @Test
  void versionJsonEnvelope() {
    var r = CliHarness.run("version", "--format", "json");
    assertThat(r.exitCode()).isEqualTo(0);
    JsonNode j = r.stdoutJson();
    assertThat(j.get("schema").asText()).isEqualTo("dcmknife/v1");
    assertThat(j.get("command").asText()).isEqualTo("version");
    assertThat(j.get("ok").asBoolean()).isTrue();
    assertThat(j.at("/result/dcm4cheVersion").asText()).isEqualTo("5.36.0");
    assertThat(j.get("warnings").isArray()).isTrue();
    assertThat(j.has("diagnosis")).isFalse();
    assertThat(j.has("error")).isFalse();
    ContractAssertions.assertValid("version", j);
  }

  @Test
  void jsonStdoutIsUtf8EvenWhenDefaultCharsetIsGbk() { // Review Focus 2
    var r = CliHarness.runWithDefaultCharset("GBK", "version", "--format", "json");
    assertThat(r.stdoutBytes()).isEqualTo(r.stdout().getBytes(StandardCharsets.UTF_8));
    assertThat(r.stdoutJson().at("/result/description").asText()).contains("DICOM 对接调试工具");
  }

  @Test
  void unknownOptionInJsonModeIsJsonError() {
    var r = CliHarness.run("version", "--format", "json", "--bogus");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
    assertThat(r.stdoutJson().at("/error/message").asText()).contains("无法识别的参数", "--bogus");
    ContractAssertions.assertEnvelopeValid(r.stdoutJson());
  }

  @Test
  void stdoutContainsOnlyJsonInJsonMode() {
    var r = CliHarness.run("version", "--format", "json", "--verbose");
    assertThat(r.exitCode()).isZero();
    ContractAssertions.assertValid("version", r.stdoutJson());
  }

  @Test
  void verboseVersionSeparatesLogsFromUtf8JsonInGbkJvm(@TempDir Path home) throws Exception {
    var java = Path.of(System.getProperty("java.home"), "bin", "java");
    var classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    Process process = new ProcessBuilder(java.toString(), "-Dfile.encoding=GBK",
        "-Dstdout.encoding=GBK", "-Dstderr.encoding=UTF-8", "-cp", classpath,
        Main.class.getName(), "version", "--format=json", "--verbose", "--home", home.toString()).start();
    try {
      assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
      var r = CliHarness.CliRun.of(process.exitValue(), process.getInputStream().readAllBytes(),
          process.getErrorStream().readAllBytes());
      assertThat(r.exitCode()).isZero();
      assertThat(r.stdoutJson().at("/result/description").asText()).isEqualTo("DICOM 对接调试工具");
      assertThat(r.stderr()).contains("执行命令：version");
      ContractAssertions.assertValid("version", r.stdoutJson());
    } finally {
      process.destroyForcibly();
    }
  }

  @Test
  void logFileRollsAtTenMegabytesAndKeepsFiveArchives(@TempDir Path logs) throws Exception {
    Path current = logs.resolve("dcmknife.log");
    try (var file = new RandomAccessFile(current.toFile(), "rw")) {
      file.setLength(10L * 1024 * 1024);
    }
    for (int i = 1; i <= 5; i++) {
      Files.writeString(logs.resolve("dcmknife.log." + i), "归档 " + i);
    }

    try {
      LoggingSetup.configure(logs, true);
      assertThat(LoggerFactory.getLogger("io.dcmknife.test").isDebugEnabled()).isTrue();
      assertThat(LoggerFactory.getLogger("org.dcm4che3.net.test").isInfoEnabled()).isTrue();
      assertThat(LoggerFactory.getLogger("other").isInfoEnabled()).isFalse();
      LoggerFactory.getLogger("io.dcmknife.test").debug("滚动后写入日志");
    } finally {
      LoggingSetup.configure(null, false);
    }

    assertThat(Files.size(logs.resolve("dcmknife.log.1"))).isEqualTo(10L * 1024 * 1024);
    assertThat(Files.readString(logs.resolve("dcmknife.log.5"))).isEqualTo("归档 4");
    assertThat(logs.resolve("dcmknife.log.6")).doesNotExist();
    assertThat(Files.readString(current)).contains("滚动后写入日志");
    assertThat(LoggerFactory.getLogger("io.dcmknife.test").isDebugEnabled()).isFalse();
    assertThat(LoggerFactory.getLogger("org.dcm4che3.net.test").isInfoEnabled()).isFalse();
  }

  @Test
  void textModeIsChinese() {
    var r = CliHarness.run("version");
    assertThat(r.stdout()).contains("版本");
  }

  @Test
  void textModeKeepsGbkConsoleEncoding() {
    var r = CliHarness.runWithDefaultCharset("GBK", "version");
    assertThat(r.exitCode()).isZero();
    assertThat(new String(r.stdoutBytes(), Charset.forName("GBK")))
        .contains("版本", "DICOM 对接调试工具");
  }

  @Test
  void helpInJsonModeWritesUsageToStderr() {
    var r = CliHarness.run("version", "--format=json", "--help");
    assertThat(r.exitCode()).isZero();
    assertThat(r.stdout()).isEmpty();
    assertThat(r.stderr()).contains("dcmknife version", "显示版本信息");
  }

  @Test
  void jsonlModeEndsWithResultLine() {
    var r = CliHarness.run("version", "--format", "jsonl");
    assertThat(r.exitCode()).isEqualTo(0);
    JsonNode last = r.lastJsonLine();
    assertThat(last.get("event").asText()).isEqualTo("result");
    ContractAssertions.assertValid("version", last);
  }

  @Test
  void invalidOptionInJsonlModeReturnsAResultLine() {
    var r = CliHarness.run("version", "--format=jsonl", "--bogus");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJsonLines()).hasSize(1);
    var line = r.lastJsonLine();
    assertThat(line.path("event").asText()).isEqualTo("result");
    assertThat(line.at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
    ContractAssertions.assertEnvelopeValid(line);
  }

  @Test
  void jsonlEventsPrecedeResultAndWarningsAlsoGoToStderr(@TempDir Path home) {
    var stdout = new ByteArrayOutputStream();
    var stderr = new ByteArrayOutputStream();
    var options = new GlobalOptions();
    options.format = Format.JSONL;
    options.home = home;
    var ctx = new CommandContext(options, utf8(stdout), utf8(stderr));
    var warning = new KnifeWarning("TEST_WARNING", "测试警告", "检查结果");

    int code = Runner.execute(ctx, "test", command -> {
      command.events().emit(new KnifeEvent("progress", Instant.EPOCH, Map.of("done", 1)));
      return CommandResult.success("test", Map.of()).withWarnings(List.of(warning));
    }, null);

    var r = CliHarness.CliRun.of(code, stdout.toByteArray(), stderr.toByteArray());
    assertThat(r.exitCode()).isZero();
    assertThat(r.stdoutJsonLines()).hasSize(2);
    var event = r.stdoutJsonLines().getFirst();
    assertThat(event.path("event").asText()).isEqualTo("progress");
    assertThat(event.path("ts").asText()).isEqualTo("1970-01-01T00:00:00Z");
    assertThat(event.path("done").asInt()).isEqualTo(1);
    assertThat(r.lastJsonLine().at("/warnings/0/code").asText()).isEqualTo("TEST_WARNING");
    assertThat(r.stderr()).contains("测试警告");
    ContractAssertions.assertEnvelopeValid(r.lastJsonLine());
  }

  @Test
  void runnerMapsBusinessErrorsToTheirExitCodes(@TempDir Path home) {
    var options = new GlobalOptions();
    options.format = Format.JSON;
    options.home = home;
    for (ErrorCode error : List.of(ErrorCode.NOT_DICOM, ErrorCode.CONFIRMATION_REQUIRED)) {
      var stdout = new ByteArrayOutputStream();
      var ctx = new CommandContext(options, utf8(stdout), utf8(new ByteArrayOutputStream()));

      int code = Runner.execute(ctx, "test", command -> {
        throw new KnifeException(error, "测试细节");
      }, null);

      var result = CliHarness.CliRun.of(code, stdout.toByteArray(), new byte[0]).stdoutJson();
      assertThat(code).isEqualTo(error == ErrorCode.NOT_DICOM ? 1 : 3);
      assertThat(result.at("/error/code").asText()).isEqualTo(error.name());
      assertThat(result.at("/error/message").asText()).contains("测试细节");
      ContractAssertions.assertEnvelopeValid(result);
    }
  }

  private static PrintStream utf8(ByteArrayOutputStream bytes) {
    return new PrintStream(bytes, true, StandardCharsets.UTF_8);
  }
}
