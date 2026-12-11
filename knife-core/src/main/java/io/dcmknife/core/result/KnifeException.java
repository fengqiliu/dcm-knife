package io.dcmknife.core.result;

/** 携带错误码的业务异常，由 CLI 统一转成失败结果。 */
public class KnifeException extends RuntimeException {
  private final ErrorCode code;
  private final String detail;
  private String hint;

  public KnifeException(ErrorCode code, String detail) {
    super(code.name() + (detail == null ? "" : ": " + detail));
    this.code = code;
    this.detail = detail;
  }

  public KnifeException(ErrorCode code, String detail, Throwable cause) {
    this(code, detail);
    initCause(cause);
  }

  /** 用更具体的提示代替错误码的默认提示。 */
  public KnifeException withHint(String hint) {
    this.hint = hint;
    return this;
  }

  public ErrorCode code() {
    return code;
  }

  public KnifeError toError() {
    KnifeError e = code.toError(detail);
    return hint == null ? e : new KnifeError(e.code(), e.message(), hint);
  }
}
