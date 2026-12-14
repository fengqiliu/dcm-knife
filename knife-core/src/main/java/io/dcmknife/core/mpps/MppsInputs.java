package io.dcmknife.core.mpps;

import io.dcmknife.core.dicom.DicomFiles;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.util.UIDUtils;

/**
 * 一次检查的影像清单：按序列分组的实例引用，以及第一个文件的患者与检查信息。所有实例须属于同一检查和同一患者；
 * 不能识别的输入使整次上报失败，避免 RIS 收到与实际影像不符的 MPPS。
 */
record MppsInputs(Attributes first, String modality, List<Series> series, int instances, int duplicates,
    int skippedDicomdir) {
  static final int MAX_INSTANCES = 100_000;

  /** 一个实例引用。{@code image} 为 true 时进 Referenced Image Sequence，否则进非图像序列。 */
  record Instance(String sopClassUid, String sopInstanceUid, boolean image) {}

  /** 一个序列：{@code header} 为该序列第一个文件的头部。 */
  record Series(String seriesInstanceUid, Attributes header, List<Instance> instances) {}

  static MppsInputs scan(List<Path> inputs, StopSignal stop) {
    Attributes first = null;
    var series = new LinkedHashMap<String, Series>();
    var modalities = new LinkedHashMap<String, Integer>();
    Set<String> seen = new HashSet<>();
    int duplicates = 0;
    int skipped = 0;
    try (var files = DicomFiles.walk(inputs)) {
      for (Path path : (Iterable<Path>) files::iterator) {
        if (stop.stopped()) throw new KnifeException(ErrorCode.STOPPED, "扫描已停止");
        var file = DicomFiles.probe(path);
        if (!file.dicom()) {
          throw new KnifeException(ErrorCode.NOT_DICOM, path + "：" + file.notDicomReason());
        }
        if (file.dicomdir()) {
          skipped++;
          continue;
        }
        String cuid = file.sopClassUid();
        String iuid = file.sopInstanceUid();
        if (iuid == null || !UIDUtils.isValid(iuid) || !UIDUtils.isValid(cuid)) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, path + " 缺少有效的 SOP 类或实例 UID");
        }
        if (!seen.add(iuid)) {
          duplicates++;
          continue;
        }
        if (seen.size() > MAX_INSTANCES) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "一次 MPPS 最多引用 " + MAX_INSTANCES + " 个实例");
        }
        Attributes header = header(path);
        String study = header.getString(Tag.StudyInstanceUID);
        String seriesUid = header.getString(Tag.SeriesInstanceUID);
        if (study == null || !UIDUtils.isValid(study) || seriesUid == null || !UIDUtils.isValid(seriesUid)) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
              path + " 缺少有效的 Study Instance UID 或 Series Instance UID");
        }
        if (first == null) {
          first = header;
        } else {
          sameExam(first, header, path);
        }
        String modality = header.getString(Tag.Modality);
        if (modality != null && !modality.isBlank()) modalities.merge(modality.strip(), 1, Integer::sum);
        series.computeIfAbsent(seriesUid, uid -> new Series(uid, header, new ArrayList<>()))
            .instances().add(new Instance(cuid, iuid, header.contains(Tag.Rows)));
      }
    }
    if (first == null) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "没有可上报 MPPS 的 DICOM 实例");
    }
    String modality = modalities.entrySet().stream().max(Map.Entry.comparingByValue(Comparator.naturalOrder()))
        .map(Map.Entry::getKey).orElse(null);
    if (modality == null) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "影像都没有 Modality (0008,0060)，无法填写 MPPS 的设备类型");
    }
    return new MppsInputs(first, modality, List.copyOf(series.values()), seen.size(), duplicates, skipped);
  }

  /** 一条 MPPS 只描述一次检查：Study Instance UID 和 Patient ID 必须一致。 */
  private static void sameExam(Attributes first, Attributes header, Path path) {
    if (!first.getString(Tag.StudyInstanceUID).equals(header.getString(Tag.StudyInstanceUID))) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, path + " 与第一个文件的 Study Instance UID 不同；"
          + "一条 MPPS 只描述一次检查，请按检查分别上报");
    }
    if (!Objects.equals(blankToNull(first.getString(Tag.PatientID)), blankToNull(header.getString(Tag.PatientID)))) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, path + " 与第一个文件的 Patient ID 不同；"
          + "同一检查的影像应属于同一患者，请先核对文件");
    }
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s.strip();
  }

  private static Attributes header(Path path) {
    try (var dis = new DicomInputStream(path.toFile())) {
      dis.setIncludeBulkData(DicomInputStream.IncludeBulkData.NO);
      return dis.readDatasetUntilPixelData();
    } catch (IOException | RuntimeException e) {
      throw new KnifeException(ErrorCode.NOT_DICOM, path + "：无法读取文件头：" + e.getMessage());
    }
  }
}
