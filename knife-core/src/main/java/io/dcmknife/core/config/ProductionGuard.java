package io.dcmknife.core.config;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;

public final class ProductionGuard {
  private ProductionGuard() {}

  public static void check(Node target, String confirmProduction) {
    if (!target.production()) {
      return;
    }
    String confirmation = "--confirm-production " + target.name();
    if (confirmProduction == null) {
      throw new KnifeException(ErrorCode.CONFIRMATION_REQUIRED, "请提供 " + confirmation);
    }
    if (!target.name().equals(confirmProduction)) {
      throw new KnifeException(ErrorCode.PRODUCTION_CONFIRMATION_MISMATCH, "请使用 " + confirmation);
    }
  }
}
