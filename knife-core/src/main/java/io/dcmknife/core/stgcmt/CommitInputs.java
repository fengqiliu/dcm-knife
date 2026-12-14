package io.dcmknife.core.stgcmt;

import io.dcmknife.core.dicom.DicomFiles;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import org.dcm4che3.util.UIDUtils;

/** 一次 N-ACTION 的完整清单。不能识别的输入使整次请求失败，避免只确认部分文件却报成功。 */
record CommitInputs(List<CommitItem> items, int duplicates, int skippedDicomdir) {
  static CommitInputs scan(List<Path> inputs, StopSignal stop) {
    var unique = new LinkedHashMap<String, CommitItem>();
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
        var item = new CommitItem(file.sopClassUid(), file.sopInstanceUid());
        if (item.sopInstanceUid() == null || !UIDUtils.isValid(item.sopInstanceUid())
            || !UIDUtils.isValid(item.sopClassUid())) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, path + " 缺少有效的 SOP 类或实例 UID");
        }
        var previous = unique.putIfAbsent(item.sopInstanceUid(), item);
        if (previous != null) {
          if (!previous.equals(item)) {
            throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "同一实例对应不同 SOP 类：" + item.sopInstanceUid());
          }
          duplicates++;
        }
        if (unique.size() > 100_000) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "一次最多确认 100000 个实例，请分批请求");
        }
      }
    }
    if (unique.isEmpty()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "没有可请求存储承诺的 DICOM 实例");
    }
    return new CommitInputs(List.copyOf(unique.values()), duplicates, skipped);
  }
}
