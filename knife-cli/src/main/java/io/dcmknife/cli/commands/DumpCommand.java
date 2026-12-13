package io.dcmknife.cli.commands;

import com.fasterxml.jackson.core.type.TypeReference;
import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.output.Format;
import io.dcmknife.cli.output.Json;
import io.dcmknife.cli.text.DumpTextView;
import io.dcmknife.core.dicom.DicomFiles;
import io.dcmknife.core.dump.DumpOptions;
import io.dcmknife.core.dump.DumpResult;
import io.dcmknife.core.dump.DumpService;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.stream.Stream;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "dump", mixinStandardHelpOptions = true, description = "显示 DICOM 文件的 tag 树")
public final class DumpCommand implements Callable<Integer> {
  static final String NAME = "dump";
  /** json 模式一次最多输出的文件数，超过时要求改用 jsonl。 */
  static final int JSON_FILE_LIMIT = 1000;

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;

  @Parameters(arity = "1..*", paramLabel = "<文件或目录>", description = "DICOM 文件或目录（目录会递归展开）")
  List<Path> inputs;

  @Option(names = "--max-value-length", paramLabel = "<N>", defaultValue = "64",
      description = "每个值最多显示的字符数，0 表示不截断（默认 64）")
  int maxValueLength;

  @Option(names = "--charset-check", description = "附带字符集诊断")
  boolean charsetCheck;

  /** 多文件 json 模式的结果；{@code files} 中失败的文件以 {@link FileError} 表示。 */
  public record MultiResult(List<Object> files, int total, int failed) {}

  /** jsonl 和 text 模式的汇总结果。 */
  public record Summary(int total, int failed) {}

  /** 单个文件失败的信息，也是 jsonl 中 {@code file_error} 事件的数据。 */
  public record FileError(String path, String code, String message) {}

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err(), parent.stop());
    return Runner.execute(ctx, NAME, this::run, DumpTextView::render);
  }

  private CommandResult run(CommandContext ctx) {
    var opts = new DumpOptions(maxValueLength, charsetCheck);
    var service = new DumpService();
    boolean singleFile = inputs.size() == 1 && Files.isRegularFile(inputs.getFirst());
    if (singleFile && ctx.format() != Format.JSONL) {
      return CommandResult.success(NAME, service.dump(inputs.getFirst(), opts));
    }
    return switch (ctx.format()) {
      case JSON -> runJson(service, opts, ctx.stop());
      case JSONL -> runStreaming(service, opts, ctx.stop(), (path, r) -> ctx.events()
          .emit(KnifeEvent.of("file", toEventData(r))), e -> ctx.events()
          .emit(KnifeEvent.of("file_error", toEventData(e))));
      case TEXT -> {
        PrintStream out = ctx.output().out();
        yield runStreaming(service, opts, ctx.stop(), (path, r) -> {
          DumpTextView.separator(out, path);
          DumpTextView.tree(r, out);
        }, e -> {
          DumpTextView.separator(out, Path.of(e.path()));
          out.println("!! 无法读取 [" + e.code() + "]：" + e.message());
        });
      }
    };
  }

  private CommandResult runJson(DumpService service, DumpOptions opts, StopSignal stop) {
    long count;
    try (Stream<Path> files = DicomFiles.walk(inputs)) {
      count = files.limit(JSON_FILE_LIMIT + 1L).count();
    }
    if (count > JSON_FILE_LIMIT) {
      throw new KnifeException(ErrorCode.TOO_MANY_FILES_FOR_JSON,
          "文件数超过 " + JSON_FILE_LIMIT + " 个");
    }
    List<Object> results = new ArrayList<>();
    int failed = 0;
    boolean stopped = false;
    try (Stream<Path> files = DicomFiles.walk(inputs)) {
      for (Path path : (Iterable<Path>) files::iterator) {
        if (stop.stopped()) {
          stopped = true;
          break;
        }
        Object r = dumpOne(service, opts, path);
        if (r instanceof FileError) {
          failed++;
        }
        results.add(r);
      }
    }
    return finish(new MultiResult(results, results.size(), failed), failed, stopped);
  }

  private CommandResult runStreaming(DumpService service, DumpOptions opts, StopSignal stop,
      FileConsumer onFile, Consumer<FileError> onError) {
    int total = 0;
    int failed = 0;
    boolean stopped = false;
    try (Stream<Path> files = DicomFiles.walk(inputs)) {
      for (Path path : (Iterable<Path>) files::iterator) {
        if (stop.stopped()) {
          stopped = true;
          break;
        }
        total++;
        Object r = dumpOne(service, opts, path);
        if (r instanceof FileError e) {
          failed++;
          onError.accept(e);
        } else {
          onFile.accept(path, (DumpResult) r);
        }
      }
    }
    return finish(new Summary(total, failed), failed, stopped);
  }

  private static Object dumpOne(DumpService service, DumpOptions opts, Path path) {
    try {
      return service.dump(path, opts);
    } catch (KnifeException e) {
      var err = e.toError();
      return new FileError(path.toString(), err.code(), err.message());
    } catch (RuntimeException e) {
      var err = ErrorCode.INTERNAL_ERROR.toError(e.getMessage());
      return new FileError(path.toString(), err.code(), err.message());
    }
  }

  /** @param stopped 进程内调用方要求停止，剩余文件未读取 */
  private static CommandResult finish(Object result, int failed, boolean stopped) {
    if (stopped) {
      return CommandResult.failure(NAME, ErrorCode.STOPPED.toError("已按要求停止，剩余文件未读取"), result);
    }
    if (failed == 0) {
      return CommandResult.success(NAME, result);
    }
    return CommandResult.failure(NAME, ErrorCode.PARTIAL_FAILURE.toError(failed + " 个文件无法读取"),
        result);
  }

  private static Map<String, Object> toEventData(Object value) {
    return Json.MAPPER.convertValue(value, new TypeReference<LinkedHashMap<String, Object>>() {});
  }

  @FunctionalInterface
  private interface FileConsumer {
    void accept(Path path, DumpResult result);
  }
}
