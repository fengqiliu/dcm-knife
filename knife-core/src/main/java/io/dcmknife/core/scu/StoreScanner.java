package io.dcmknife.core.scu;

import io.dcmknife.core.dicom.DicomFileInfo;
import io.dcmknife.core.dicom.DicomFiles;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.result.BatchSummary.FileFailure;
import io.dcmknife.core.result.ErrorCode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** 扫描输入，区分可发送的 DICOM 文件和要跳过的文件（非 DICOM、DICOMDIR）。 */
public final class StoreScanner {
  private StoreScanner() {}

  public record ScanResult(List<StoreItem> items, List<FileFailure> skipped) {}

  public static ScanResult scan(List<Path> inputs, EventSink events) {
    List<StoreItem> items = new ArrayList<>();
    List<FileFailure> skipped = new ArrayList<>();
    try (Stream<Path> files = DicomFiles.walk(inputs)) {
      files.forEach(p -> {
        DicomFileInfo info = DicomFiles.probe(p);
        if (!info.dicom()) {
          var e = ErrorCode.NOT_DICOM.toError(info.notDicomReason());
          skipped.add(new FileFailure(p.toString(), e.code(), e.message()));
        } else if (info.dicomdir()) {
          var e = ErrorCode.SKIPPED_DICOMDIR.toError(null);
          skipped.add(new FileFailure(p.toString(), e.code(), e.message()));
        } else {
          items.add(new StoreItem(p, info.sopClassUid(), info.sopInstanceUid(), info.transferSyntaxUid(),
              info.size()));
        }
      });
    }
    return new ScanResult(items, skipped);
  }
}
