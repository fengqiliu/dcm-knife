package io.dcmknife.core.dump;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;

/**
 * dump 选项。
 *
 * @param maxValueLength 每个值最多显示的字符数，超出部分以 {@code …} 截断；0 表示不截断
 * @param charsetCheck 是否附带字符集诊断
 */
public record DumpOptions(int maxValueLength, boolean charsetCheck) {
  public static final int DEFAULT_MAX_VALUE_LENGTH = 64;

  public DumpOptions {
    if (maxValueLength < 0) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--max-value-length 不能小于 0");
    }
  }

  public static DumpOptions defaults() {
    return new DumpOptions(DEFAULT_MAX_VALUE_LENGTH, false);
  }
}
