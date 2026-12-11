package io.dcmknife.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class NodeCommandTest {
  @Test
  void addListForceAndRemove(@TempDir Path temp) {
    var cli = CliHarness.withHome(temp.resolve("影像 数据"));
    var added = cli.run("node", "add", "pacs", "PACS@10.0.0.1:104", "--production",
        "--description", "生产归档", "--format", "json");
    assertThat(added.exitCode()).isZero();
    ContractAssertions.assertValid("node", added.stdoutJson());
    assertThat(added.stdoutJson().at("/result/node/description").asText()).isEqualTo("生产归档");

    var listed = cli.run("node", "list", "--format", "json");
    assertThat(listed.exitCode()).isZero();
    ContractAssertions.assertValid("node", listed.stdoutJson());
    assertThat(listed.stdoutJson().at("/result/nodes/0/production").asBoolean()).isTrue();
    assertThat(listed.stdoutJson().at("/result/nodes/0/tls/enabled").asBoolean()).isFalse();

    var duplicate = cli.run("node", "add", "pacs", "QA@localhost:104", "--format=json");
    assertThat(duplicate.exitCode()).isEqualTo(2);
    assertThat(duplicate.stdoutJson().at("/error/code").asText()).isEqualTo("NODE_EXISTS");

    assertThat(cli.run("node", "add", "pacs", "QA@localhost:104", "--force").exitCode()).isZero();
    var removed = cli.run("node", "rm", "pacs", "--format=jsonl");
    assertThat(removed.exitCode()).isZero();
    ContractAssertions.assertValid("node", removed.lastJsonLine());
    assertThat(removed.lastJsonLine().at("/result/node/aet").asText()).isEqualTo("QA");
    assertThat(cli.run("node", "list").stdout()).contains("暂无节点");
    assertThat(cli.run("node", "rm", "missing", "--format=json").stdoutJson()
        .at("/error/code").asText()).isEqualTo("NODE_NOT_FOUND");
  }

  @Test
  void homeFallbackIsReportedInBothEnvelopeAndStderr(@TempDir Path temp) throws Exception {
    Path badHome = Files.createFile(temp.resolve("已存在的文件"));
    String previous = System.setProperty("user.home", temp.toString());
    try {
      var result = CliHarness.withHome(badHome).run("node", "list", "--format=json");
      assertThat(result.exitCode()).isZero();
      assertThat(result.stdoutJson().at("/warnings/0/code").asText()).isEqualTo("HOME_FALLBACK");
      assertThat(result.stderr()).contains("便携目录不可写");
      assertThat(temp.resolve(".dcmknife/logs/dcmknife.log")).exists();
      ContractAssertions.assertValid("node", result.stdoutJson());
    } finally {
      System.setProperty("user.home", previous);
    }
  }

  @Test
  void globalOptionsApplyOnTheNodeGroupAndItsSubcommands(@TempDir Path temp) {
    var cli = CliHarness.withHome(temp);
    var result = cli.run("node", "--format=json", "list");
    assertThat(result.exitCode()).isZero();
    assertThat(result.stdoutJson().path("command").asText()).isEqualTo("node");
    ContractAssertions.assertValid("node", result.stdoutJson());

    var invalid = cli.run("node", "--format=json", "add", "pacs");
    assertThat(invalid.exitCode()).isEqualTo(2);
    assertThat(invalid.stdoutJson().path("command").asText()).isEqualTo("node");
    assertThat(invalid.stdoutJson().at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
  }
}
