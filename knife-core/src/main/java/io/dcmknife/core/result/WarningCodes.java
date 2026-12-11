package io.dcmknife.core.result;

/**
 * 稳定的英文警告码。后续任务只追加值，已有值不允许改名。
 *
 * <p>Task 2 起陆续加入：HOME_FALLBACK、CHARSET_MISMATCH、MAPPING_CONTAINS_PHI、FIREWALL_MAY_BLOCK。
 */
public enum WarningCodes {
  ;

  private final String message;
  private final String hint;

  WarningCodes(String message, String hint) {
    this.message = message;
    this.hint = hint;
  }

  public String message() {
    return message;
  }

  public String hint() {
    return hint;
  }

  /** 生成警告，{@code detail} 不为空时拼在 message 后面。 */
  public KnifeWarning toWarning(String detail) {
    return new KnifeWarning(name(), Messages.join(message, detail), hint);
  }
}
