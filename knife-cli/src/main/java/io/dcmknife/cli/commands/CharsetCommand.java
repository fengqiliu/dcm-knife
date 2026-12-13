package io.dcmknife.cli.commands;

import com.fasterxml.jackson.core.type.TypeReference;
import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.output.Format;
import io.dcmknife.cli.output.Json;
import io.dcmknife.cli.text.BatchTextView;
import io.dcmknife.cli.text.CharsetTextView;
import io.dcmknife.core.charset.CharsetCandidates;
import io.dcmknife.core.charset.CharsetDiagnoser;
import io.dcmknife.core.charset.CharsetFixer;
import io.dcmknife.core.charset.CharsetReport;
import io.dcmknife.core.charset.CharsetReport.Verdict;
import io.dcmknife.core.dicom.BatchRewriter;
import io.dcmknife.core.dicom.DicomFiles;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.result.BatchSummary;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.result.WarningCodes;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.Stream;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "charset", description = "字符集诊断与修复", mixinStandardHelpOptions = true,
    subcommands = {CharsetCommand.Check.class, CharsetCommand.Fix.class})
public final class CharsetCommand implements Callable<Integer> {
  static final String NAME = "charset";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;

  /** check 在 json 模式下的结果。{@code files} 的元素为 {@link FileReport} 或 {@link DumpCommand.FileError}。 */
  public record CheckResult(List<Object> files, int total, int mismatched, int failed) {}

  /** check 在 jsonl 和 text 模式下的汇总结果。 */
  public record CheckSummary(int total, int mismatched, int failed) {}

  public record FileReport(String path, CharsetReport report) {}

  @Override
  public Integer call() {
    return Runner.execute(context(), NAME, ctx -> {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请选择 charset check 或 charset fix");
    }, null);
  }

  CommandContext context() {
    return new CommandContext(global, parent.out(), parent.err(), parent.stop());
  }

  @Command(name = "check", description = "诊断字符集声明与字段内容是否一致", mixinStandardHelpOptions = true)
  public static final class Check implements Callable<Integer> {
    @ParentCommand CharsetCommand parent;

    @Parameters(arity = "1..*", paramLabel = "<文件或目录>", description = "DICOM 文件或目录")
    List<Path> inputs;

    @Override
    public Integer call() {
      return Runner.execute(parent.context(), NAME, this::run, CharsetTextView::render);
    }

    private CommandResult run(CommandContext ctx) {
      if (ctx.format() == Format.JSON) {
        try (Stream<Path> files = DicomFiles.walk(inputs)) {
          if (files.limit(DumpCommand.JSON_FILE_LIMIT + 1L).count() > DumpCommand.JSON_FILE_LIMIT) {
            throw new KnifeException(ErrorCode.TOO_MANY_FILES_FOR_JSON,
                "文件数超过 " + DumpCommand.JSON_FILE_LIMIT + " 个");
          }
        }
      }
      List<Object> collected = new ArrayList<>();
      PrintStream out = ctx.output().out();
      int total = 0;
      int mismatched = 0;
      int failed = 0;
      boolean stopped = false;
      try (Stream<Path> files = DicomFiles.walk(inputs)) {
        for (Path path : (Iterable<Path>) files::iterator) {
          if (ctx.stop().stopped()) {
            stopped = true;
            break;
          }
          total++;
          Object item;
          try {
            CharsetReport report = CharsetDiagnoser.diagnose(path);
            if (isProblem(report)) {
              mismatched++;
            }
            item = new FileReport(path.toString(), report);
          } catch (KnifeException e) {
            failed++;
            var err = e.toError();
            item = new DumpCommand.FileError(path.toString(), err.code(), err.message());
          }
          switch (ctx.format()) {
            case JSON -> collected.add(item);
            case JSONL -> ctx.events().emit(KnifeEvent.of(
                item instanceof FileReport ? "file" : "file_error", toEventData(item)));
            case TEXT -> CharsetTextView.file(item, out);
          }
        }
      }
      Object result = ctx.format() == Format.JSON
          ? new CheckResult(collected, total, mismatched, failed)
          : new CheckSummary(total, mismatched, failed);
      CommandResult r = stopped
          ? CommandResult.failure(NAME, ErrorCode.STOPPED.toError("已按要求停止，剩余文件未检查"), result)
          : failed == 0 ? CommandResult.success(NAME, result)
          : CommandResult.failure(NAME,
              ErrorCode.PARTIAL_FAILURE.toError(failed + " 个文件无法读取"), result);
      if (mismatched > 0) {
        r = r.withWarnings(List.of(WarningCodes.CHARSET_MISMATCH.toWarning(
            mismatched + " 个文件的字符集声明与内容不一致或未声明")));
      }
      return r;
    }

    private static boolean isProblem(CharsetReport r) {
      return r.verdict() == Verdict.MISMATCH_SUSPECTED || r.verdict() == Verdict.UNDECLARED_NON_ASCII;
    }
  }

  @Command(name = "fix", description = "按指定编码重新解释文本字段，写成 UTF-8 或 GB18030",
      mixinStandardHelpOptions = true)
  public static final class Fix implements Callable<Integer> {
    @ParentCommand CharsetCommand parent;

    @Parameters(arity = "1..*", paramLabel = "<文件或目录>", description = "DICOM 文件或目录")
    List<Path> inputs;

    @Option(names = "--from", required = true, paramLabel = "<编码>",
        description = "文件内容实际使用的编码：gb18030、gbk、ir58、utf8、latin1")
    String from;

    @Option(names = "--to", required = true, paramLabel = "<编码>", description = "写出的编码：utf8 或 gb18030")
    String to;

    @Option(names = {"-o", "--output"}, paramLabel = "<目录>", description = "输出目录（保留相对路径）")
    Path output;

    @Option(names = "--in-place", description = "原地修改，原文件备份为 .bak")
    boolean inPlace;

    @Override
    public Integer call() {
      return Runner.execute(parent.context(), NAME, this::run, BatchTextView::render);
    }

    private CommandResult run(CommandContext ctx) {
      var target = new BatchRewriter.Target(inputs, output, inPlace);
      String source = CharsetCandidates.normalize(from);
      String dest = CharsetCandidates.normalize(to);
      CharsetFixer.checkCodes(source, dest);
      BatchSummary summary = BatchRewriter.run(target, ds -> CharsetFixer.fix(ds, source, dest),
          (dir, rel, result) -> dir.resolve(rel), ctx.events(), ctx.stop());
      return BatchResults.toResult(NAME, summary);
    }
  }

  static Map<String, Object> toEventData(Object value) {
    return Json.MAPPER.convertValue(value, new TypeReference<LinkedHashMap<String, Object>>() {});
  }
}
