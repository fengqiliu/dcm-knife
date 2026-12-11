package io.dcmknife.core.anon;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.file.Path;

/**
 * 脱敏选项。命名模式中的 {@code {n}} 按原 PatientID 首次出现的顺序编号（从 1 开始，补零到 6 位）。
 *
 * @param keepUids 保留原 UID（默认按批次一致地重映射）
 * @param patientNamePattern 为 null 时使用 {@value #DEFAULT_NAME_PATTERN}
 * @param patientIdPattern 为 null 时使用 {@value #DEFAULT_ID_PATTERN}
 * @param keepPrivate 保留私有 tag（默认清除）
 * @param mappingFile 映射表路径，为 null 时写到 {@code data/anon/<yyyyMMdd-HHmmss>-mapping.csv}
 */
public record AnonOptions(
    Path outputDir, boolean keepUids, String patientNamePattern, String patientIdPattern,
    boolean keepPrivate, Path mappingFile) {
  public static final String DEFAULT_NAME_PATTERN = "ANON^{n}";
  public static final String DEFAULT_ID_PATTERN = "ANON{n}";

  public AnonOptions {
    if (outputDir == null) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "脱敏必须用 -o <目录> 指定输出目录，不支持原地修改");
    }
    patientNamePattern = patientNamePattern == null ? DEFAULT_NAME_PATTERN : patientNamePattern;
    patientIdPattern = patientIdPattern == null ? DEFAULT_ID_PATTERN : patientIdPattern;
  }
}
