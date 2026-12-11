package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.text.BatchTextView;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.edit.EditRequest;
import io.dcmknife.core.edit.EditService;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "edit", mixinStandardHelpOptions = true, description = "批量修改或删除 tag",
    footer = {"", "示例：",
        "  dcmknife edit 影像目录 --set PatientID=P2 --del AccessionNumber -o 输出目录",
        "  dcmknife edit a.dcm --set \"RequestAttributesSequence[0].RequestedProcedureID=RP1\" --in-place"})
public final class EditCommand implements Callable<Integer> {
  static final String NAME = "edit";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;

  @Parameters(arity = "1..*", paramLabel = "<文件或目录>", description = "DICOM 文件或目录")
  List<Path> inputs;

  @Option(names = "--set", paramLabel = "<TAG=值>",
      description = "设置值，可重复；TAG 可用关键字、(gggg,eeee)、gggg,eeee、序列路径 Seq[0].Keyword，私有 tag 写成 00091001:LO")
  List<String> sets = new ArrayList<>();

  @Option(names = "--del", paramLabel = "<TAG>", description = "删除 tag，可重复")
  List<String> deletes = new ArrayList<>();

  @Option(names = {"-o", "--output"}, paramLabel = "<目录>", description = "输出目录（保留相对路径）")
  Path output;

  @Option(names = "--in-place", description = "原地修改，原文件备份为 .bak")
  boolean inPlace;

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err());
    return Runner.execute(ctx, NAME, this::run, BatchTextView::render);
  }

  private CommandResult run(CommandContext ctx) {
    Map<TagPath, String> parsedSets = new LinkedHashMap<>();
    for (String s : sets) {
      int eq = s.indexOf('=');
      if (eq <= 0) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--set 需要写成 TAG=值，当前为 '" + s + "'");
      }
      parsedSets.put(TagPath.parse(s.substring(0, eq)), s.substring(eq + 1));
    }
    List<TagPath> parsedDeletes = deletes.stream().map(TagPath::parse).toList();
    var request = new EditRequest(inputs, parsedSets, parsedDeletes, output, inPlace);
    return BatchResults.toResult(NAME, new EditService().run(request, ctx.events()));
  }
}
