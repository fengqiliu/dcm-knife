package io.dcmknife.core.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProductionGuardTest {
  private static final Node PRODUCTION =
      new Node("production", "PACS", "localhost", 104, true, null, null);
  private static final Node PROD = new Node("prod", "PACS", "10.0.0.5", 104, true, null, null);
  private static final List<Node> NODES =
      List.of(new Node("test", "TEST", "10.0.0.9", 104, false, null, null), PROD);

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
    ProductionGuard.check(new Node(null, "TEST", "10.0.0.9", 104, false, null, null), NODES, null);
  }

  @Test
  void adHocAddressOfProductionNodeRequiresConfirmation() {
    var adHoc = new Node(null, "PACS", "10.0.0.5", 104, false, null, null);
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> ProductionGuard.check(adHoc, NODES, null))
        .satisfies(e -> {
          assertThat(e.code()).isEqualTo(ErrorCode.CONFIRMATION_REQUIRED);
          assertThat(e.getMessage()).contains("prod", "10.0.0.5:104").endsWith("--confirm-production prod");
        });
  }

  @Test
  void nonProductionAliasWithProductionAddressRequiresConfirmation() {
    var alias = new Node("alias", "OTHER", "10.0.0.5", 104, false, null, null);
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> ProductionGuard.check(alias, NODES, null))
        .extracting(KnifeException::code).isEqualTo(ErrorCode.CONFIRMATION_REQUIRED);
  }

  @Test
  void hostComparisonIgnoresCaseAndTrailingDot() {
    var prod = new Node("prod", "PACS", "Pacs.Example", 104, true, null, null);
    var alias = new Node("alias", "PACS", "PACS.EXAMPLE.", 104, false, null, null);
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> ProductionGuard.check(alias, List.of(prod), null))
        .extracting(KnifeException::code).isEqualTo(ErrorCode.CONFIRMATION_REQUIRED);
  }

  @Test
  void confirmationNamesTheProductionNode() {
    var alias = new Node("alias", "OTHER", "10.0.0.5", 104, false, null, null);
    ProductionGuard.check(alias, NODES, "prod");
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> ProductionGuard.check(alias, NODES, "alias"))
        .satisfies(e -> {
          assertThat(e.code()).isEqualTo(ErrorCode.PRODUCTION_CONFIRMATION_MISMATCH);
          assertThat(e.getMessage()).endsWith("--confirm-production prod");
        });
  }

  @Test
  void differentPortIsNotProduction() {
    ProductionGuard.check(new Node(null, "PACS", "10.0.0.5", 105, false, null, null), NODES, null);
  }
}
