package io.dcmknife.core.result;

final class Messages {
  private Messages() {}

  static String join(String message, String detail) {
    return detail == null || detail.isBlank() ? message : message + "：" + detail;
  }
}
