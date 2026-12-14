package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.text.DiagnosisTextView;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.config.ProductionGuard;
import io.dcmknife.core.config.SettingsStore;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.stgcmt.CommitClient;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "commit", mixinStandardHelpOptions = true,
    description = "对已发送的影像请求存储承诺，在原关联等待回报，不发送或删除影像")
public final class CommitCommand implements Callable<Integer> {
  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;
  @Mixin NetworkOptions network;

  @Parameters(index = "0", paramLabel = "<节点>", description = "节点名，或 AE@主机:端口")
  String target;

  @Parameters(index = "1..*", arity = "1..*", paramLabel = "<文件或目录>", description = "已发送的 DICOM 文件或目录")
  List<Path> inputs;

  @Option(names = "--report-timeout", defaultValue = "60", paramLabel = "<秒>",
      description = "N-ACTION 成功后等待回报的时间（默认 60 秒）")
  int reportTimeout;

  @Option(names = "--listen-port", paramLabel = "<端口>",
      description = "同时监听此端口，接收 PACS 另开关联的回报（默认取设置中的 commitListenPort；0 表示只等原关联）")
  Integer listenPort;

  @Option(names = "--confirm-production", paramLabel = "<节点名>", description = "目标为生产节点时须填写生产节点名")
  String confirmProduction;

  @Override
  public Integer call() {
    return Runner.execute(parent.context(global), "commit", this::run, CommitCommand::render);
  }

  private CommandResult run(CommandContext ctx) {
    if (reportTimeout < 1 || reportTimeout > 86_400) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--report-timeout 必须在 1 到 86400 秒之间");
    }
    Integer port = listenPort != null ? listenPort : new SettingsStore(ctx.paths()).load().commitListenPort();
    if (port != null && (port < 0 || port > 65_535)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--listen-port 必须在 0 到 65535 之间");
    }
    var node = network.resolve(ctx, target);
    ProductionGuard.check(node, new NodeStore(ctx.paths()).list(), confirmProduction);
    try (var connector = network.connector(ctx)) {
      var response = CommitClient.request(connector, node, inputs, reportTimeout, port, ctx.stop(),
          EventSink.NOOP);
      var error = response.diagnosis().error();
      var result = error == null ? CommandResult.success("commit", response.result())
          : CommandResult.failure("commit", error, response.result());
      return result.withDiagnosis(response.diagnosis());
    }
  }

  private static void render(CommandResult r, PrintStream out) {
    var v = (CommitClient.Result) r.result();
    out.println("存储承诺 " + v.transactionUid() + "，请求 " + v.requested() + " 个实例，重复 " + v.duplicates()
        + "，跳过 DICOMDIR " + v.skippedDicomdir());
    if (v.actionStatus() != null) out.println("N-ACTION 状态 " + v.actionStatus());
    if (v.listenPort() != null) out.println("同时在端口 " + v.listenPort() + " 接收另开关联的回报");
    var report = v.report();
    if (report == null) {
      out.println("未取得有效的存储承诺回报，承诺结果未知");
    } else {
      out.println("存储承诺成功 " + report.succeeded() + "，失败 " + report.failed() + "（经"
          + ("new".equals(v.reportVia()) ? "另开关联" : "原关联") + "回报，来自 " + v.reportFrom() + "）");
      for (var f : report.failures()) {
        out.printf("  %s  0x%04X  %s%n", f.sopInstanceUid(), f.reason(), f.reasonText());
      }
      if (report.failed() > report.failures().size()) {
        out.println("仅显示前 " + report.failures().size() + " 条失败明细");
      }
    }
    DiagnosisTextView.render((AssociationReport) r.diagnosis(), out);
  }
}
