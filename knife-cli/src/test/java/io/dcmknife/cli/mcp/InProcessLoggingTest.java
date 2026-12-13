package io.dcmknife.cli.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.dcmknife.cli.logging.LoggingSetup;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/** MCP 进程启动时配置的日志文件在进程内执行工具后仍然有效（工具调用不重新配置日志）。 */
class InProcessLoggingTest {
  @TempDir Path home;
  @TempDir Path mcpLogs;

  @Test
  void toolCallKeepsTheMcpProcessLogFile() throws Exception {
    Runnable closeLogs = LoggingSetup.configure(mcpLogs, false);
    try {
      var tools = new CommandTools(home, List.of(), new PrintStream(OutputStream.nullOutputStream()));
      ToolResult r = tools.call("version", new ObjectMapper().readTree("{}"), CommandToolsTest.ctx());
      assertThat(r.isError()).isFalse();
      LoggerFactory.getLogger("io.dcmknife.test").warn("工具调用之后的日志");
    } finally {
      closeLogs.run();
    }
    assertThat(Files.readString(mcpLogs.resolve("dcmknife.log"), StandardCharsets.UTF_8))
        .contains("工具调用之后的日志");
  }
}
