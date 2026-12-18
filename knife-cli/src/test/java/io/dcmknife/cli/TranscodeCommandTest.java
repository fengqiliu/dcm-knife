package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestDicom;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 测试类路径上没有编解码库；压缩成功的情况由发行包冒烟测试覆盖。 */
class TranscodeCommandTest {
  @Test
  void missingCodecIsReported(@TempDir Path d) {
    TestDicom.ct().write(d.resolve("影像/a.dcm"));
    var r = CliHarness.run("transcode", d.resolve("影像").toString(), "--to", "jxl-lossless",
        "-o", d.resolve("输出").toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    var j = r.stdoutJson();
    ContractAssertions.assertEnvelopeValid(j);
    assertThat(j.at("/error/code").asText()).isEqualTo("CODEC_UNAVAILABLE");
    assertThat(d.resolve("输出")).doesNotExist();
  }

  /** 结果与 edit、gen 一样是 BatchSummary，它们的契约测试覆盖真实输出；这里保证 schema 不走样。 */
  @Test
  void resultSchemaMatchesOtherBatchCommands() {
    var schema = SchemaCatalog.load(SchemaCatalog.resultResource("transcode")).orElseThrow();
    var edit = SchemaCatalog.load(SchemaCatalog.resultResource("edit")).orElseThrow();
    assertThat(schema.path("$ref")).isEqualTo(edit.path("$ref"));
    assertThat(schema.path("$defs")).isEqualTo(edit.path("$defs"));
  }

  @Test
  void rejectsUnknownTarget(@TempDir Path d) {
    TestDicom.ct().write(d.resolve("a.dcm"));
    var r = CliHarness.run("transcode", d.resolve("a.dcm").toString(), "--to", "jpeg",
        "-o", d.resolve("out").toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
    assertThat(r.stdoutJson().at("/error/message").asText()).contains("jxl-lossless");
  }
}
