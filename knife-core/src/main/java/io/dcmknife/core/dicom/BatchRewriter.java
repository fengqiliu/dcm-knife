package io.dcmknife.core.dicom;

import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.event.KnifeEvent;
import io.dcmknife.core.result.BatchSummary;
import io.dcmknife.core.result.BatchSummary.FileFailure;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomInputStream.IncludeBulkData;
import org.dcm4che3.io.DicomOutputStream;

/**
 * 批量改写 DICOM 文件（edit、anon、charset fix 共用）。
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
          processOne(file, target, relative, transform, namer, events, collector);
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

  private static void processOne(Path file, Target target, Path relative, Transform transform,
      OutputNamer namer, EventSink events, BatchSummary.Collector collector) {
    boolean inPlace = target.inPlace();
    DicomFileInfo info = DicomFiles.probe(file);
    if (!info.dicom()) {
      skip(events, collector, file, ErrorCode.NOT_DICOM, info.notDicomReason());
      return;
    }
    if (info.dicomdir()) {
      skip(events, collector, file, ErrorCode.SKIPPED_DICOMDIR, null);
      return;
    }
    try {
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
      Path output = inPlace ? file : namer.outputFor(target.outputDir(), relative, result);
      if (!inPlace && Files.exists(output) && Files.isSameFile(output, file)) {
        // 映射盘、UNC、8.3 短名、联接或符号链接指向同一文件时，路径字符串比较拦不住
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
            "输出文件 " + output + " 与输入文件 " + file + " 是同一个文件；如需原地修改请用 --in-place");
      }
      Attributes newFmi = result.createFileMetaInformation(ts == null ? UID.ExplicitVRLittleEndian : ts);
      if (fmi != null && fmi.containsValue(Tag.SourceApplicationEntityTitle)) {
        newFmi.setString(Tag.SourceApplicationEntityTitle, VR.AE,
            fmi.getString(Tag.SourceApplicationEntityTitle));
      }
      // 原地修改时备份原文件；写到目录时若已有同名文件（例如另一个序列的 IM00001），也先备份，绝不静默覆盖
      Path backup = null;
      if (Files.exists(output)) {
        backup = FileWriteSupport.backupPath(output);
        Files.copy(output, backup, StandardCopyOption.COPY_ATTRIBUTES);
      }
      FileWriteSupport.writeAtomically(output, out -> {
        var dos = new DicomOutputStream(out, UID.ExplicitVRLittleEndian);
        dos.writeDataset(newFmi, result);
        dos.finish();
      });
      collector.succeeded();
      events.emit(KnifeEvent.of("file_done", backup == null
          ? data("path", file.toString(), "output", output.toString())
          : data("path", file.toString(), "output", output.toString(), "backup", backup.toString())));
    } catch (KnifeException e) {
      var err = e.toError();
      fail(events, collector, file, err.code(), err.message());
    } catch (IOException | RuntimeException e) {
      String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
      var err = ErrorCode.IO_ERROR.toError(detail);
      fail(events, collector, file, err.code(), err.message());
    }
  }

  private static void skip(EventSink events, BatchSummary.Collector collector, Path file,
      ErrorCode code, String detail) {
    var err = code.toError(detail);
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
