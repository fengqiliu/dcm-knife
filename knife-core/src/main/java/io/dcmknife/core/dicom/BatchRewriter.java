package io.dcmknife.core.dicom;

import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.result.BatchSummary;
import io.dcmknife.core.result.BatchSummary.FileFailure;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeError;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomInputStream.IncludeBulkData;
import org.dcm4che3.io.DicomOutputStream;

/**
 * 批量改写 DICOM 文件（edit、anon、charset fix、transcode 共用）。
 *
 * <ul>
 *   <li>逐个文件流式处理：完整读入（含像素数据）→ 变换 → 按原传输语法写出，文件元信息按新数据集重新生成；
 *   <li>输出到目录时保留相对路径；原地修改，或输出位置已有同名文件时，先把将被替换的文件备份为 {@code .bak}（已存在时依次编号）；
 *   <li>非 DICOM 文件和 DICOMDIR 记为跳过，单个文件出错记为失败，都不影响后续文件；
 *   <li>事件：{@code file_done {path, output, backup?}}、{@code file_skipped|file_error {path, code, message}}、
 *       每 100 个文件和结束时 {@code progress {done, total, failed}}。
 * </ul>
 */
public final class BatchRewriter {
  static final int PROGRESS_EVERY = 100;

  /** 对单个数据集的变换，返回新的数据集（可以修改并返回传入对象）。 */
  @FunctionalInterface
  public interface Transform {
    Attributes apply(Attributes dataset);
  }

  /** 根据变换后的数据集决定输出路径（仅输出到目录时使用）；默认保留相对路径。 */
  @FunctionalInterface
  public interface OutputNamer {
    Path outputFor(Path outputDir, Path relativeDefault, Attributes result);
  }

  /** 直接按文件处理、不读入数据集的步骤（{@link #runFiles}），用于改变像素编码。任一方法抛异常都只让该文件失败。 */
  public interface FileStep {
    /** 有值时跳过该文件，并以它为原因。 */
    Optional<KnifeError> skipReason(Path file, DicomFileInfo info) throws IOException;

    void write(Path file, OutputStream out) throws IOException;

    /** 核对写出的临时文件 {@code written}（可先原位修正），不通过时抛 {@link KnifeException}；此时输出位置还没有改动。 */
    void verify(Path file, Path written) throws IOException;
  }

  /** 处理一个已确认是 DICOM 影像的文件；抛 {@link Skip} 表示跳过。 */
  @FunctionalInterface
  private interface Processor {
    Written process(Path file, Path relative, DicomFileInfo info) throws IOException;
  }

  private record Written(Path output, Path backup) {}

  /** 用来中断单个文件的处理并记为跳过。 */
  private static final class Skip extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final transient KnifeError reason;

    Skip(KnifeError reason) {
      super(reason.message(), null, false, false);
      this.reason = reason;
    }
  }

  /** 输入和输出方式：{@code outputDir} 与 {@code inPlace} 必须二选一。 */
  public record Target(List<Path> inputs, Path outputDir, boolean inPlace) {
    public Target {
      if (inputs == null || inputs.isEmpty()) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "至少需要一个输入文件或目录");
      }
      if ((outputDir == null) == !inPlace) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
            "必须二选一：用 -o <目录> 写到新目录，或用 --in-place 原地修改（会保留 .bak 备份）");
      }
      inputs = List.copyOf(inputs);
    }
  }

  private BatchRewriter() {}

  public static BatchSummary run(Target target, Transform transform, EventSink events) {
    return run(target, transform, (dir, rel, result) -> dir.resolve(rel), events);
  }

  public static BatchSummary run(Target target, Transform transform, OutputNamer namer,
      EventSink events) {
    return run(target, transform, namer, events, StopSignal.NEVER);
  }

  /** {@code stop} 被触发后不再处理后续文件，也不为它们记录结果；结束时照常发送最后一次 progress。 */
  public static BatchSummary run(Target target, Transform transform, OutputNamer namer,
      EventSink events, StopSignal stop) {
    return runEach(target, (file, relative, info) -> rewrite(file, target, relative, transform, namer), events, stop);
  }

  /** 按文件处理，遍历、跳过、备份、事件和停止的规则与 {@link #run} 相同。核对通过后才备份已有的同名输出并替换。 */
  public static BatchSummary runFiles(Target target, FileStep step, EventSink events, StopSignal stop) {
    return runEach(target, (file, relative, info) -> {
      Optional<KnifeError> skip = step.skipReason(file, info);
      if (skip.isPresent()) {
        throw new Skip(skip.get());
      }
      Path output = target.inPlace() ? file : target.outputDir().resolve(relative);
      checkNotSameFile(file, output, target.inPlace());
      Path[] backup = new Path[1];
      FileWriteSupport.writeAtomically(output, out -> step.write(file, out), part -> {
        step.verify(file, part);
        backup[0] = backup(output);
      });
      return new Written(output, backup[0]);
    }, events, stop);
  }

  private static BatchSummary runEach(Target target, Processor processor, EventSink events, StopSignal stop) {
    validate(target);
    long total;
    try (Stream<Path> files = DicomFiles.walk(target.inputs())) {
      total = files.count();
    }
    var collector = new BatchSummary.Collector();
    for (Path root : target.inputs()) {
      if (stop.stopped()) {
        break;
      }
      boolean rootIsDir = Files.isDirectory(root);
      try (Stream<Path> files = DicomFiles.walk(List.of(root))) {
        for (Path file : (Iterable<Path>) files::iterator) {
          if (stop.stopped()) {
            break;
          }
          Path relative = rootIsDir ? root.relativize(file) : file.getFileName();
          processOne(file, relative, processor, events, collector);
          if (collector.done() % PROGRESS_EVERY == 0) {
            progress(events, collector, total);
          }
        }
      }
    }
    if (collector.done() % PROGRESS_EVERY != 0 || collector.done() == 0) {
      progress(events, collector, total);
    }
    return collector.build();
  }

  private static void processOne(Path file, Path relative, Processor processor, EventSink events,
      BatchSummary.Collector collector) {
    DicomFileInfo info = DicomFiles.probe(file);
    if (!info.dicom()) {
      skip(events, collector, file, ErrorCode.NOT_DICOM.toError(info.notDicomReason()));
      return;
    }
    if (info.dicomdir()) {
      skip(events, collector, file, ErrorCode.SKIPPED_DICOMDIR.toError(null));
      return;
    }
    try {
      Written w = processor.process(file, relative, info);
      collector.succeeded();
      events.emit(KnifeEvent.of("file_done", w.backup() == null
          ? data("path", file.toString(), "output", w.output().toString())
          : data("path", file.toString(), "output", w.output().toString(), "backup", w.backup().toString())));
    } catch (Skip e) {
      skip(events, collector, file, e.reason);
    } catch (KnifeException e) {
      var err = e.toError();
      fail(events, collector, file, err.code(), err.message());
    } catch (IOException | RuntimeException | LinkageError e) {
      String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
      var err = ErrorCode.IO_ERROR.toError(detail);
      fail(events, collector, file, err.code(), err.message());
    }
  }

  /** 读入数据集、变换后按原传输语法写出。 */
  private static Written rewrite(Path file, Target target, Path relative, Transform transform, OutputNamer namer)
      throws IOException {
    Attributes fmi;
    Attributes dataset;
    String ts;
    try (DicomInputStream dis = new DicomInputStream(file.toFile())) {
      dis.setIncludeBulkData(IncludeBulkData.YES);
      fmi = dis.readFileMetaInformation();
      dataset = dis.readDataset();
      ts = fmi == null ? dis.getTransferSyntax()
          : fmi.getString(Tag.TransferSyntaxUID, dis.getTransferSyntax());
    }
    Attributes result = transform.apply(dataset);
    Path output = target.inPlace() ? file : namer.outputFor(target.outputDir(), relative, result);
    checkNotSameFile(file, output, target.inPlace());
    Attributes newFmi = result.createFileMetaInformation(ts == null ? UID.ExplicitVRLittleEndian : ts);
    if (fmi != null && fmi.containsValue(Tag.SourceApplicationEntityTitle)) {
      newFmi.setString(Tag.SourceApplicationEntityTitle, VR.AE,
          fmi.getString(Tag.SourceApplicationEntityTitle));
    }
    Path backup = backup(output);
    FileWriteSupport.writeAtomically(output, out -> {
      var dos = new DicomOutputStream(out, UID.ExplicitVRLittleEndian);
      dos.writeDataset(newFmi, result);
      dos.finish();
    });
    return new Written(output, backup);
  }

  /** 映射盘、UNC、8.3 短名、联接或符号链接指向同一文件时，路径字符串比较拦不住，这里按文件本身检查。 */
  private static void checkNotSameFile(Path file, Path output, boolean inPlace) throws IOException {
    if (!inPlace && Files.exists(output) && Files.isSameFile(output, file)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
          "输出文件 " + output + " 与输入文件 " + file + " 是同一个文件；如需原地修改请用 --in-place");
    }
  }

  /**
   * 原地修改时备份原文件；写到目录时若已有同名文件（例如另一个序列的 IM00001），也先备份，绝不静默覆盖。
   * 没有已有文件时返回 null。
   */
  private static Path backup(Path output) throws IOException {
    if (!Files.exists(output)) {
      return null;
    }
    Path backup = FileWriteSupport.backupPath(output);
    Files.copy(output, backup, StandardCopyOption.COPY_ATTRIBUTES);
    return backup;
  }

  private static void skip(EventSink events, BatchSummary.Collector collector, Path file,
      KnifeError err) {
    collector.skipped(new FileFailure(file.toString(), err.code(), err.message()));
    events.emit(KnifeEvent.of("file_skipped",
        data("path", file.toString(), "code", err.code(), "message", err.message())));
  }

  private static void fail(EventSink events, BatchSummary.Collector collector, Path file,
      String code, String message) {
    collector.failed(new FileFailure(file.toString(), code, message));
    events.emit(KnifeEvent.of("file_error",
        data("path", file.toString(), "code", code, "message", message)));
  }

  private static void progress(EventSink events, BatchSummary.Collector collector, long total) {
    events.emit(KnifeEvent.of("progress",
        data("done", collector.done(), "total", (int) total, "failed", collector.failedCount())));
  }

  /** 检查输出目录不在输入目录之内、也不会覆盖输入文件；不合法时报 {@code INVALID_ARGUMENT}。 */
  public static void validate(Target target) {
    if (target.outputDir() == null) {
      return;
    }
    Path out = target.outputDir().toAbsolutePath().normalize();
    for (Path input : target.inputs()) {
      Path in = input.toAbsolutePath().normalize();
      if (Files.isDirectory(in) && out.startsWith(in)) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
            "输出目录 " + target.outputDir() + " 不能位于输入目录 " + input + " 之内");
      }
      if (!Files.isDirectory(in) && out.resolve(in.getFileName()).equals(in)) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
            "输出文件会覆盖输入文件 " + input + "；如需原地修改请用 --in-place");
      }
    }
  }

  private static Map<String, Object> data(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }
}
