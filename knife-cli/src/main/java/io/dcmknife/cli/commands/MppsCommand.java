package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.text.DiagnosisTextView;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.config.ProductionGuard;
import io.dcmknife.core.diag.AssociationReport;
import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.mpps.MppsClient;
import io.dcmknife.core.result.CommandResult;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "mpps", mixinStandardHelpOptions = true,
    description = "按一次检查的影像向 RIS 上报 MPPS（N-CREATE，再按需 N-SET），不发送或修改影像")
public final class MppsCommand implements Callable<Integer> {
  static final String NAME = "mpps";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;
  @Mixin NetworkOptions network;

  @Parameters(index = "0", paramLabel = "<节点>", description = "节点名，或 AE@主机:端口")
  String target;

  @Parameters(index = "1..*", arity = "1..*", paramLabel = "<文件或目录>", description = "同一检查的 DICOM 文件或目录")
  List<Path> inputs;

  @Option(names = "--status", defaultValue = "completed", paramLabel = "<状态>",
      description = "最终状态：completed（默认）、discontinued，或 in-progress（只发 N-CREATE）")
  String status;

  @Option(names = "--confirm-production", paramLabel = "<节点名>", description = "目标为生产节点时须填写生产节点名")
  String confirmProduction;

  @Override
  public Integer call() {
    return Runner.execute(parent.context(global), NAME, this::run, MppsCommand::render);
  }

  private CommandResult run(CommandContext ctx) {
    String state = MppsClient.parseStatus(status);
    var node = network.resolve(ctx, target);
    ProductionGuard.check(node, new NodeStore(ctx.paths()).list(), confirmProduction);
    try (var connector = network.connector(ctx)) {
      var response = MppsClient.report(connector, node, inputs, state, ctx.stop());
      var error = response.diagnosis().error();
      var result = error == null ? CommandResult.success(NAME, response.result())
          : CommandResult.failure(NAME, error, response.result());
      return result.withDiagnosis(response.diagnosis());
    }
  }

  private static void render(CommandResult r, PrintStream out) {
    var v = (MppsClient.Result) r.result();
    out.println("MPPS " + v.sopInstanceUid() + "（PPS ID " + v.performedProcedureStepId() + "），目标状态 "
        + v.requestedStatus());
    out.println("检查 " + v.studyInstanceUid() + (v.accessionNumber() == null ? "" : "，Accession " + v.accessionNumber())
        + "，" + v.series() + " 个序列 " + v.instances() + " 个实例，重复 " + v.duplicates() + "，跳过 DICOMDIR "
        + v.skippedDicomdir());
    if (v.create() == null) {
      out.println("N-CREATE 未发出或未收到响应，原因见下方关联诊断");
    } else {
      step(out, "N-CREATE（IN PROGRESS）", v.create());
      if (!MppsClient.IN_PROGRESS.equals(v.requestedStatus())) {
        step(out, "N-SET（" + v.requestedStatus() + "）", v.set());
      }
    }
    DiagnosisTextView.render((AssociationReport) r.diagnosis(), out);
  }

  private static void step(PrintStream out, String label, StatusInfo s) {
    out.println(label + "：" + (s == null ? "未发出" : s.hex() + " " + s.messageZh()));
  }
}
