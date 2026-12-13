package io.dcmknife.core.mpps;

/**
 * MPPS 的一条检查结果。
 *
 * @param level {@code error} 或 {@code warn}
 * @param code 稳定的英文代码，如 {@code MISSING_PPS_ID}
 */
public record MppsFinding(String level, String code, String messageZh) {
  static MppsFinding error(String code, String messageZh) {
    return new MppsFinding("error", code, messageZh);
  }

  static MppsFinding warn(String code, String messageZh) {
    return new MppsFinding("warn", code, messageZh);
  }
}
