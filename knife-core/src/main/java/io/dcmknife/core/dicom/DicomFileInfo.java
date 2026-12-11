package io.dcmknife.core.dicom;

import java.nio.file.Path;

/**
 * 文件探测结果。{@code dicom=false} 时 {@code notDicomReason} 给出中文原因，其余 UID 字段为 null。
 */
public record DicomFileInfo(
    Path path,
    boolean dicom,
    String sopClassUid,
    String sopInstanceUid,
    String transferSyntaxUid,
    boolean dicomdir,
    long size,
    String notDicomReason) {

  static DicomFileInfo notDicom(Path path, long size, String reason) {
    return new DicomFileInfo(path, false, null, null, null, false, size, reason);
  }
}
