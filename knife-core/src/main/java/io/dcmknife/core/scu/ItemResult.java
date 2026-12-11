package io.dcmknife.core.scu;

/**
 * 单个文件的发送结果。
 *
 * @param result {@code SUCCESS}、{@code WARNING}、{@code FAILED}、{@code NOT_SENT}、{@code SKIPPED}
 * @param status 响应状态码（如 {@code 0xA700}），没有收到响应时为 null
 */
public record ItemResult(String path, String sopInstanceUid, String result, String status, String code,
    String message) {
  public static final String SUCCESS = "SUCCESS";
  public static final String WARNING = "WARNING";
  public static final String FAILED = "FAILED";
  public static final String NOT_SENT = "NOT_SENT";
  public static final String SKIPPED = "SKIPPED";
}
