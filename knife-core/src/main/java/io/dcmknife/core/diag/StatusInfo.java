package io.dcmknife.core.diag;

/**
 * DIMSE 状态码的中文说明。
 *
 * @param hex 形如 {@code 0xA700}
 * @param hintZh 处理建议，没有时为空字符串
 */
public record StatusInfo(String hex, Category category, String messageZh, String hintZh) {

  public enum Category {
    SUCCESS,
    PENDING,
    CANCEL,
    WARNING,
    FAILURE
  }
}
