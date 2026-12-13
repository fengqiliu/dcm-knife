package io.dcmknife.cli.commands;

import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.logging.LoggingSetup;
import io.dcmknife.cli.mcp.CommandTools;
import io.dcmknife.cli.mcp.McpOptions;
import io.dcmknife.cli.mcp.McpServer;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

/**
 * stdio 上的 MCP 服务：把 dcmknife 命令作为工具提供给 Claude Code、Claude Desktop 等 Agent。启动后 stdout 只写
 * JSON-RPC 消息（每行一个），{@code System.out} 改指向 stderr；stdin 结束时停止后台服务并退出。
 */
@Command(name = "mcp", mixinStandardHelpOptions = true,
    description = "以 MCP 服务（stdio）运行，供 Claude Code、Claude Desktop 等 Agent 调用",
    footer = {"", "示例：",
        "  claude mcp add dcmknife -- <解压目录>\\dcmknife.cmd mcp --root D:\\影像（Windows）",
        "  claude mcp add dcmknife -- <解压目录>/dcmknife mcp --root /data/images（Linux、macOS）",
        "", "默认遮蔽患者姓名、ID 等身份信息，--allow-phi 关闭遮蔽；文件工具只能访问 --root 指定的目录"
            + "和 便携目录/data（总是允许）；向生产节点发送需要由人确认。"})
public final class McpCommand implements Callable<Integer> {
  static final String NAME = "mcp";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;

  @Option(names = "--root", paramLabel = "<目录>",
      description = "文件工具允许访问的目录，可重复；便携目录/data 总是允许")
  List<Path> roots = new ArrayList<>();

  @Option(names = "--allow-phi", description = "不遮蔽返回给模型的患者身份信息（只在确有需要时由人开启）")
  boolean allowPhi;

  @Override
  public Integer call() {
    var ctx = parent.context(global);
    AppPaths paths;
    List<Path> checked = new ArrayList<>();
    try {
      paths = ctx.paths();
      for (Path root : roots) {
        if (!Files.isDirectory(root)) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--root 须为已存在的目录：" + root);
        }
        checked.add(root.toAbsolutePath().normalize());
      }
    } catch (KnifeException e) {
      return Runner.execute(ctx, NAME, c -> {
        throw e;
      }, null);
    }
    PrintStream rpcOut = new PrintStream(parent.out(), false, StandardCharsets.UTF_8);
    PrintStream originalOut = System.out;
    System.setOut(parent.err()); // 任何直接写 System.out 的代码都不会混进 JSON-RPC 流
    Runnable closeLogs = LoggingSetup.configure(paths.logs(), ctx.verbose());
    try {
      var tools = new CommandTools(paths.home(), checked, allowPhi, parent.err());
      var server = new McpServer(System.in, rpcOut, tools,
          new McpOptions(VersionCommand.info().version(), instructions(tools)));
      return server.serve();
    } finally {
      closeLogs.run();
      System.setOut(originalOut);
    }
  }

  private String instructions(CommandTools tools) {
    String roots = String.join("、", tools.roots().stream().map(Path::toString).toList());
    return String.join("\n",
        "dcmknife 是 DICOM 对接调试工具。每个工具对应一个 dcmknife 命令，结果（structuredContent）与命令行"
            + " --format json 的外层结构相同：schema、command、ok、result、diagnosis、error、warnings；ok 为 false 时"
            + " isError 为真，error.code 和 error.hint 说明原因和处理办法。",
        allowPhi
            ? "患者信息遮蔽：已关闭（--allow-phi），结果中含真实的患者身份信息。"
            : "患者信息遮蔽：已开启。所有 PN 字段（姓名）和患者 ID、出生日期、地址等替换为 ***，字符集诊断只保留结论"
                + "（validIn、suggested、verdict），不返回原始字节和解码文本；UID、检查日期等保留。收到的影像路径中按患者 ID"
                + " 分的目录名替换为 ***；其他文件路径、私有 tag 和自由文本中的身份信息不在遮蔽范围内。被遮蔽的结果在 _meta 中带 dcmknife/masked。",
        "生产节点：工具参数中没有 --confirm-production。向生产节点（或与其主机和端口相同的临时地址、别名）执行"
            + " store、move 时，会向人发出确认请求；客户端不支持确认时返回 CONFIRMATION_REQUIRED，需要由人在命令行执行。"
            + "生产节点不能通过本服务删除或覆盖。",
        "文件访问：文件和目录参数只能位于以下目录：" + roots + "。其中便携目录下的 data 总是允许，get、scp_store 等"
            + "不指定输出目录时写到它下面（如 data/retrieved、data/received），之后可以继续用 dump 等工具处理。",
        "模拟服务端：scp_store_start、scp_mwl_start、scp_qr_start 在后台启动，用对应的 _status 查看事件，_stop"
            + " 停止并取得汇总。");
  }
}
