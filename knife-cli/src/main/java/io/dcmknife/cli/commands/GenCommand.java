package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.text.BatchTextView;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.gen.Generator;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

@Command(name = "gen", mixinStandardHelpOptions = true, description = "从内置或文件模板生成 DICOM 测试数据",
    footer = {"文件模板保留像素及其他原始信息，生成结果不保证脱敏。",
        "示例：dcmknife gen --template builtin:CT --studies 2 --series 3 --instances 10 -o test"})
public final class GenCommand implements Callable<Integer> {
  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;

  @Option(names = "--template", required = true, description = "builtin:CT、MR、CR、DX、US 或模板文件路径")
  String template;
  @Option(names = {"-o", "--output"}, required = true, description = "输出目录")
  Path output;
  @Option(names = "--studies", defaultValue = "1", description = "检查数")
  int studies;
  @Option(names = "--series", defaultValue = "1", description = "每检查序列数")
  int series;
  @Option(names = {"--instances", "--count"}, defaultValue = "1", description = "每序列实例数")
  int instances;
  @Option(names = "--patient-id", description = "患者 ID 规则，{n} 表示检查序号")
  String patientId;
  @Option(names = "--patient-name", description = "患者姓名规则，{n} 表示检查序号")
  String patientName;

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err());
    return Runner.execute(ctx, "gen", context -> {
      var req = new Generator.Request(template, output, studies, series, instances, patientId, patientName);
      return BatchResults.toResult("gen", new Generator().run(req, context.events(), StopSignal.NEVER));
    }, BatchTextView::render);
  }
}
