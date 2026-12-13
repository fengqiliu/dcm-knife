package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.text.BatchTextView;
import io.dcmknife.core.anon.AnonOptions;
import io.dcmknife.core.anon.AnonService;
import io.dcmknife.core.anon.AnonService.AnonResult;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.WarningCodes;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "anon", mixinStandardHelpOptions = true,
    description = "按 DICOM PS3.15 基础配置脱敏，输出到新目录，并生成映射表")
public final class AnonCommand implements Callable<Integer> {
  static final String NAME = "anon";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;

  @Parameters(arity = "1..*", paramLabel = "<文件或目录>", description = "DICOM 文件或目录")
  List<Path> inputs;

  @Option(names = {"-o", "--output"}, paramLabel = "<目录>",
      description = "输出目录（必填）；文件按 <Study>/<Series>/<SOP>.dcm 存放")
  Path output;

  @Option(names = "--keep-uids", description = "保留原 UID（默认按批次一致地重映射）")
  boolean keepUids;

  @Option(names = "--patient-name", paramLabel = "<模式>",
      description = "替换后的患者姓名，{n} 为编号（默认 ANON^{n}）")
  String patientNamePattern;

  @Option(names = "--patient-id", paramLabel = "<模式>", description = "替换后的患者 ID，{n} 为编号（默认 ANON{n}）")
  String patientIdPattern;

  @Option(names = "--keep-private", description = "保留私有 tag（默认清除）")
  boolean keepPrivate;

  @Option(names = "--mapping", paramLabel = "<文件>",
      description = "映射表路径（默认 便携目录/data/anon/<时间>-mapping.csv）")
  Path mapping;

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err(), parent.stop());
    return Runner.execute(ctx, NAME, this::run, AnonCommand::render);
  }

  private CommandResult run(CommandContext ctx) {
    var opts = new AnonOptions(output, keepUids, patientNamePattern, patientIdPattern, keepPrivate, mapping);
    AnonResult result = new AnonService(ctx.paths()).run(inputs, opts, ctx.events(), ctx.stop());
    CommandResult r = result.summary().failed() == 0
        ? CommandResult.success(NAME, result)
        : CommandResult.failure(NAME,
            ErrorCode.PARTIAL_FAILURE.toError(result.summary().failed() + " 个文件处理失败"), result);
    List<io.dcmknife.core.result.KnifeWarning> warnings = new ArrayList<>(r.warnings());
    warnings.add(WarningCodes.MAPPING_CONTAINS_PHI.toWarning(null));
    return r.withWarnings(warnings);
  }

  private static void render(CommandResult r, PrintStream out) {
    if (r.result() instanceof AnonResult a) {
      BatchTextView.render(CommandResult.success(NAME, a.summary()), out);
      out.println("映射表：" + a.mappingFile());
    }
  }
}
