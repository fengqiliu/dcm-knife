package io.dcmknife.core.hl7;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.config.Node;
import io.dcmknife.core.config.NodeStore;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Hl7TargetTest {
  @TempDir Path home;
  private NodeStore nodes;

  @BeforeEach
  void setUp() {
    nodes = new NodeStore(AppPaths.resolve(home, null));
  }

  private void assertRejected(String ref, ErrorCode code, String text) {
    assertThatExceptionOfType(KnifeException.class).isThrownBy(() -> Hl7Target.resolve(ref, nodes))
        .satisfies(e -> {
          assertThat(e.code()).isEqualTo(code);
          assertThat(e.getMessage()).contains(text);
        });
  }

  @Test
  void acceptsAddressesAndSavedNodes() {
    var his = new Node("his", "HIS", "10.0.0.7", 2575, true, null, null);
    nodes.add(his, false);
    assertThat(Hl7Target.resolve("his", nodes)).isEqualTo(his);
    var adHoc = Hl7Target.resolve("10.0.0.5:2575", nodes);
    assertThat(adHoc.host()).isEqualTo("10.0.0.5");
    assertThat(adHoc.port()).isEqualTo(2575);
    assertThat(adHoc.name()).isNull();
    assertThat(adHoc.production()).isFalse();
  }

  @Test
  void rejectsOtherForms() {
    assertRejected("HIS@10.0.0.5:2575", ErrorCode.INVALID_ARGUMENT, "主机:端口");
    assertRejected("10.0.0.5:99999", ErrorCode.INVALID_ARGUMENT, "端口");
    assertRejected("unknown", ErrorCode.NODE_NOT_FOUND, "unknown");
  }

  @Test
  void neverDowngradesTlsNodesToPlainText() {
    nodes.add(new Node("ris", "RIS", "10.0.0.5", 2575, false, null, new Node.TlsConfig(true)), false);
    assertRejected("ris", ErrorCode.INVALID_ARGUMENT, "TLS");
  }
}
