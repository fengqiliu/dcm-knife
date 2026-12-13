package io.dcmknife.cli.mcp;

/** 以 JSON-RPC 错误返回的异常。 */
public final class McpError extends RuntimeException {
  public static final int PARSE_ERROR = -32700;
  public static final int INVALID_REQUEST = -32600;
  public static final int METHOD_NOT_FOUND = -32601;
  public static final int INVALID_PARAMS = -32602;
  public static final int INTERNAL_ERROR = -32603;

  private final int code;

  public McpError(int code, String message) {
    super(message);
    this.code = code;
  }

  public int code() {
    return code;
  }
}
