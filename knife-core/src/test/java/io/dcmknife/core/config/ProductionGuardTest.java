package io.dcmknife.core.config;

import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import org.junit.jupiter.api.Test;

class ProductionGuardTest {
  private static final Node PRODUCTION =
      new Node("production", "PACS", "localhost", 104, true, null, null);

  @Test
  void productionRequiresExactSavedName() {
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> ProductionGuard.check(PRODUCTION, null)).extracting(KnifeException::code)
        .isEqualTo(ErrorCode.CONFIRMATION_REQUIRED);
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> ProductionGuard.check(PRODUCTION, "yes")).extracting(KnifeException::code)
        .isEqualTo(ErrorCode.PRODUCTION_CONFIRMATION_MISMATCH);
    ProductionGuard.check(PRODUCTION, "production");
  }

  @Test
  void nonProductionDoesNotNeedConfirmation() {
    ProductionGuard.check(new Node(null, "TEST", "localhost", 104, false, null, null), null);
  }
}
