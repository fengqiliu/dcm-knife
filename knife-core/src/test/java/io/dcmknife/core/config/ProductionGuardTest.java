package io.dcmknife.core.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

  @ParameterizedTest
  @ValueSource(strings = {"127.000.000.001", "127.1", "127.0.1", "2130706433", "127.0.0.1."})
  void alternativeIpv4SpellingsMatchProductionAddress(String host) {
    var prod = new Node("prod", "PACS", "127.0.0.1", 11112, true, null, null);
    var adHoc = new Node(null, "PACS", host, 11112, false, null, null);
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> ProductionGuard.check(adHoc, List.of(prod), null))
        .extracting(KnifeException::code).isEqualTo(ErrorCode.CONFIRMATION_REQUIRED);
  }

  @Test
  void numericSpellingsAreCanonicalizedWithoutDns() {
    assertThat(ProductionGuard.sameAddress(new Node(null, "A", "10.1", 104, false, null, null),
        new Node(null, "B", "10.0.0.1", 104, false, null, null))).isTrue();
    assertThat(ProductionGuard.sameAddress(new Node(null, "A", "127.0.0.2", 104, false, null, null),
        new Node(null, "B", "127.0.0.1", 104, false, null, null))).isFalse();
    assertThat(ProductionGuard.sameAddress(new Node(null, "A", "256.0.0.1", 104, false, null, null),
        new Node(null, "B", "0.0.0.1", 104, false, null, null))).isFalse();
    assertThat(ProductionGuard.sameAddress(new Node(null, "A", "99999999999999999999", 104, false, null, null),
        new Node(null, "B", "127.0.0.1", 104, false, null, null))).isFalse();
  }

  @Test
  void differentPortIsNotProduction() {
    ProductionGuard.check(new Node(null, "PACS", "10.0.0.5", 105, false, null, null), NODES, null);
  }

  /** 同一台主机的 HL7 端口与 DICOM 端口不同，HL7 发送只比较主机。 */
  @Test
  void hostCheckIgnoresPort() {
    var target = new Node(null, "HL7", "10.0.0.5", 2575, false, null, null);
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> ProductionGuard.checkHost(target, NODES, null))
        .satisfies(e -> {
          assertThat(e.code()).isEqualTo(ErrorCode.CONFIRMATION_REQUIRED);
          assertThat(e.getMessage()).endsWith("--confirm-production prod");
        });
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> ProductionGuard.checkHost(target, NODES, "test")).extracting(KnifeException::code)
        .isEqualTo(ErrorCode.PRODUCTION_CONFIRMATION_MISMATCH);
    ProductionGuard.checkHost(target, NODES, "prod");
    ProductionGuard.check(target, NODES, null); // DICOM 命令的规则不变
    ProductionGuard.checkHost(new Node(null, "HL7", "10.0.0.9", 2575, false, null, null), NODES, null);
  }

  @Test
  void hostCheckPrefersTheNodeWithTheSamePort() {
    var hl7 = new Node("his", "HIS", "10.0.0.5", 2575, true, null, null);
    var target = new Node(null, "HL7", "10.0.0.5", 2575, false, null, null);
    assertThat(ProductionGuard.productionHost(target, List.of(PROD, hl7))).contains(hl7);
    assertThat(ProductionGuard.productionHost(PROD, List.of(hl7, PROD))).contains(PROD);
  }
}
