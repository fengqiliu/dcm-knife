package io.dcmknife.core.anon;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.dicom.BatchRewriter;
import io.dcmknife.core.dicom.PathNames;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.BatchSummary;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.dcm4che3.deident.DeIdentifier;

/**
 * 按 DICOM PS3.15 附录 E 基础配置脱敏。UID 由 {@link DeIdentifier#remapUID} 重映射（按原值确定，批次内一致，
 * 检查、序列、图像层级不变）；患者姓名和 ID 按命名模式回填；输出为 {@code <out>/<Study>/<Series>/<SOP>.dcm}，
 * 文件名不含原始信息。映射表单独写到便携目录，不放在输出目录里。
 */
public class AnonService {
  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
  private static final int[] UID_TAGS = {Tag.StudyInstanceUID, Tag.SeriesInstanceUID, Tag.SOPInstanceUID};

  private final AppPaths paths;

  public AnonService(AppPaths paths) {
    this.paths = paths;
  }

  public record AnonResult(BatchSummary summary, Path mappingFile) {}

  public AnonResult run(List<Path> inputs, AnonOptions opts, EventSink events) {
    return run(inputs, opts, events, StopSignal.NEVER);
  }

  public AnonResult run(List<Path> inputs, AnonOptions opts, EventSink events, StopSignal stop) {
    var target = new BatchRewriter.Target(inputs, opts.outputDir(), false);
    Path mappingPath = opts.mappingFile() != null ? opts.mappingFile() : defaultMappingPath();
    Path out = opts.outputDir().toAbsolutePath().normalize();
    if (mappingPath.toAbsolutePath().normalize().startsWith(out)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
          "映射表含原始患者信息，不能放在输出目录 " + opts.outputDir() + " 里");
    }
    DeIdentifier deid = opts.keepUids()
        ? new DeIdentifier(DeIdentifier.Option.BasicApplicationConfidentialityProfile,
            DeIdentifier.Option.RetainUIDsOption)
        : new DeIdentifier(DeIdentifier.Option.BasicApplicationConfidentialityProfile);
    Map<String, Integer> patientNumbers = new HashMap<>();
    try (var mapping = new AnonMapping.Writer(mappingPath)) {
      BatchSummary summary = BatchRewriter.run(target,
          ds -> anonymize(ds, opts, deid, patientNumbers, mapping),
          AnonService::outputPath, events, stop);
      mapping.commit();
      return new AnonResult(summary, mapping.path());
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "写映射表 " + mappingPath + " 失败：" + e.getMessage(), e);
    }
  }

  private static Attributes anonymize(Attributes ds, AnonOptions opts, DeIdentifier deid,
      Map<String, Integer> patientNumbers, AnonMapping.Writer mapping) {
    String origName = ds.getString(Tag.PatientName);
    String origId = ds.getString(Tag.PatientID, "");
    String origAccession = ds.getString(Tag.AccessionNumber);
    String[] origUids = new String[UID_TAGS.length];
    for (int i = 0; i < UID_TAGS.length; i++) {
      origUids[i] = ds.getString(UID_TAGS[i]);
    }
    Attributes privates = opts.keepPrivate() ? privateAttributes(ds) : null;

    deid.deidentify(ds);

    int n;
    synchronized (patientNumbers) {
      n = patientNumbers.computeIfAbsent(origId, k -> patientNumbers.size() + 1);
    }
    String number = String.format("%06d", n);
    String newName = opts.patientNamePattern().replace("{n}", number);
    String newId = opts.patientIdPattern().replace("{n}", number);
    ds.setString(Tag.PatientName, VR.PN, newName);
    ds.setString(Tag.PatientID, VR.LO, newId);
    if (privates != null) {
      ds.addAll(privates);
    }

    try {
      mapping.add("PatientName", origName, newName);
      mapping.add("PatientID", origId, newId);
      if (origAccession != null) {
        mapping.add("AccessionNumber", origAccession, ds.getString(Tag.AccessionNumber, ""));
      }
      if (!opts.keepUids()) {
        String[] keywords = {"StudyInstanceUID", "SeriesInstanceUID", "SOPInstanceUID"};
        for (int i = 0; i < UID_TAGS.length; i++) {
          if (origUids[i] != null) {
            mapping.add(keywords[i], origUids[i], ds.getString(UID_TAGS[i]));
          }
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return ds;
  }

  private static Attributes privateAttributes(Attributes ds) {
    Attributes privates = new Attributes();
    for (int tag : ds.tags()) {
      if (((tag >>> 16) & 1) != 0) {
        privates.setValue(tag, ds.getVR(tag), ds.getValue(tag));
      }
    }
    return privates;
  }

  private static Path outputPath(Path outputDir, Path relativeDefault, Attributes result) {
    return outputDir
        .resolve(PathNames.safeSegment(result.getString(Tag.StudyInstanceUID)))
        .resolve(PathNames.safeSegment(result.getString(Tag.SeriesInstanceUID)))
        .resolve(PathNames.safeSegment(result.getString(Tag.SOPInstanceUID)) + ".dcm");
  }

  private Path defaultMappingPath() {
    String stamp = LocalDateTime.now().format(STAMP);
    Path candidate = paths.anon().resolve(stamp + "-mapping.csv");
    for (int i = 1; Files.exists(candidate); i++) {
      candidate = paths.anon().resolve(stamp + "-" + i + "-mapping.csv");
    }
    return candidate;
  }
}
