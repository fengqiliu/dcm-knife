package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.testing.TestDicom;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class AnonCommandTest {
  @Test
  void warnsMappingIsSensitive(@TempDir Path d) {
    TestDicom.ct().patient("张三", "P1").write(d.resolve("影像 数据/a.dcm"));
    var h = CliHarness.withHome(d.resolve("home"));
    var r = h.run("anon", d.resolve("影像 数据").toString(), "-o", d.resolve("输出").toString(),
        "--format", "json");
    assertThat(r.exitCode()).isZero();
    var j = r.stdoutJson();
    assertThat(j.at("/warnings/0/code").asText()).isEqualTo("MAPPING_CONTAINS_PHI");
    ContractAssertions.assertValid("anon", j);
    assertThat(j.at("/result/summary/succeeded").asInt()).isEqualTo(1);
    assertThat(Path.of(j.at("/result/mappingFile").asText())).exists()
        .startsWith(d.resolve("home"));
  }

  @Test
  void requiresOutputDir(@TempDir Path d) {
    TestDicom.ct().write(d.resolve("a.dcm"));
    var r = CliHarness.run("anon", d.resolve("a.dcm").toString(), "--format", "json");
    assertThat(r.exitCode()).isEqualTo(2);
    assertThat(r.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  }

  @Test
  void jsonlEventsAndTextOptions(@TempDir Path d) throws Exception {
    TestDicom.ct().patient("张三", "P1").write(d.resolve("in/a.dcm"));
    var r = CliHarness.run("anon", d.resolve("in").toString(), "-o", d.resolve("out").toString(),
        "--patient-name", "X^{n}", "--patient-id", "X{n}", "--mapping", d.resolve("m 表.csv").toString(),
        "--format", "jsonl");
    assertThat(r.exitCode()).isZero();
    var lines = r.stdoutJsonLines();
    lines.subList(0, lines.size() - 1).forEach(l -> ContractAssertions.assertEventValid("batch", l));
    ContractAssertions.assertValid("anon", r.lastJsonLine());
    assertThat(Files.readString(d.resolve("m 表.csv"))).contains("X000001");

    var text = CliHarness.run("anon", d.resolve("in").toString(), "-o", d.resolve("out2").toString());
    assertThat(text.stdout()).contains("成功 1 个", "映射表");
    assertThat(text.stderr()).contains("映射表含原始患者信息");
  }
}
