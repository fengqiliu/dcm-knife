package io.dcmknife.core.dump;

import io.dcmknife.core.charset.CharsetReport;
import java.util.List;

/**
 * 单个文件的 dump 结果。
 *
 * @param charset 字符集诊断结果，未要求诊断时为 null
 */
public record DumpResult(String path, FileMeta fileMeta, List<DumpNode> dataset, CharsetReport charset) {

  /** 文件元信息；文件没有元信息时除 transferSyntax 外均为 null。 */
  public record FileMeta(
      String transferSyntaxUid,
      String transferSyntaxName,
      String mediaStorageSopClassUid,
      String implementationClassUid,
      String implementationVersionName,
      String sourceAet) {}
}
