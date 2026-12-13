package io.dcmknife.core.mpps;

/**
 * MPPS 的一条检查结果。
 *
 * @param level {@code error} 或 {@code warn}
 * @param code 稳定的英文代码，如 {@code MISSING_PPS_ID}
 * @param messageZh 中文说明，不含患者信息等具体值
 * @param field 与工作列表不一致的字段（{@code patientId}、{@code patientName}、{@code studyInstanceUid}），
 *     其他检查结果为 null
 * @param mppsValue 不一致时 MPPS 中的值
 * @param worklistValue 不一致时工作列表中的值
 */
public record MppsFinding(String level, String code, String messageZh, String field, String mppsValue,
    String worklistValue) {

  public MppsFinding(String level, String code, String messageZh) {
    this(level, code, messageZh, null, null, null);
  }

  static MppsFinding error(String code, String messageZh) {
    return new MppsFinding("error", code, messageZh);
  }

  static MppsFinding warn(String code, String messageZh) {
    return new MppsFinding("warn", code, messageZh);
  }
}
