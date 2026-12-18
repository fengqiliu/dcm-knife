package io.dcmknife.cli.commands;

import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.text.BatchTextView;
import io.dcmknife.core.image.TranscodeService;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "transcode", mixinStandardHelpOptions = true,
    description = "把 DICOM 文件无损压缩为 JPEG XL，逐帧核对像素后写到新目录",
    footer = {"已是 JPEG XL、可能有损或没有像素数据的文件会跳过；实例 UID 保持不变。",
        "示例：dcmknife transcode 影像目录 --to jxl-lossless -o 输出目录"})
public final class TranscodeCommand implements Callable<Integer> {
  static final String NAME = "transcode";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;

  @Parameters(arity = "1..*", paramLabel = "<文件或目录>", description = "DICOM 文件或目录")
  List<Path> inputs;

  @Option(names = "--to", required = true, paramLabel = "<格式>",
      description = "目标格式，目前只有 " + TranscodeService.JXL_LOSSLESS + "（JPEG XL 无损，1.2.840.10008.1.2.4.110）")
  String to;

  @Option(names = {"-o", "--output"}, required = true, paramLabel = "<目录>",
      description = "输出目录，保留相对路径；已有同名文件时先备份为 .bak")
  Path output;

  @Override
  public Integer call() {
    var ctx = parent.context(global);
    return Runner.execute(ctx, NAME, c -> BatchResults.toResult(NAME,
        new TranscodeService().run(to, inputs, output, c.events(), c.stop())), BatchTextView::render);
  }
}
