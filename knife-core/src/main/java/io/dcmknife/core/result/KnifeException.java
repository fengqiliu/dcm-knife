package io.dcmknife.core.result;

/** 携带错误码的业务异常，由 CLI 统一转成失败结果。 */
public class KnifeException extends RuntimeException {
  private final ErrorCode code;
  private final String detail;

  public KnifeException(ErrorCode code, String detail) {
    super(code.name() + (detail == null ? "" : ": " + detail));
    this.code = code;
    this.detail = detail;
  }

  public KnifeException(ErrorCode code, String detail, Throwable cause) {
    this(code, detail);
    initCause(cause);
  }

  public ErrorCode code() {
    return code;
  }

  public KnifeError toError() {
    return code.toError(detail);
  }
}
