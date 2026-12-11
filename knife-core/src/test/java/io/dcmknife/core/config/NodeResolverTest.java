package io.dcmknife.core.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NodeResolverTest {
  @Test
  void adHocAddressMatchingProductionUsesTheSavedNode(@TempDir Path temp) {
    var store = new NodeStore(AppPaths.resolve(temp, null));
    store.add(new Node("test", "TEST", "pacs.example", 104, false, null, null), false);
    var production = new Node("prod", "PACS", "Pacs.Example", 104, true, null, null);
    store.add(production, false);
    var resolver = new NodeResolver(store);
    var matched = resolver.resolve(NodeRef.parse("ANYAE@pacs.example.:104"));
    assertThat(matched).isEqualTo(production);
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> ProductionGuard.check(matched, null))
        .extracting(KnifeException::code).isEqualTo(ErrorCode.CONFIRMATION_REQUIRED);
    assertThat(resolver.resolve(NodeRef.parse("prod"))).isEqualTo(production);
    var other = resolver.resolve(NodeRef.parse("ANYAE@pacs.example:105"));
    assertThat(other.name()).isNull();
    assertThat(other.production()).isFalse();
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> resolver.resolve(NodeRef.parse("missing")))
        .extracting(KnifeException::code).isEqualTo(ErrorCode.NODE_NOT_FOUND);
  }

  @Test
  void parsesAdHocAtPortBoundaries() {
    assertThat(NodeRef.parse("STORESCP@127.0.0.1:1").isAdHoc()).isTrue();
    assertThat(NodeRef.parse("STORESCP@127.0.0.1:65535").isAdHoc()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"ABCDEFGHIJKLMNOPQ@h:1", "A\\B@h:1", "   @h:104", "A@h:0", "A@h:65536", "A@h", "A@:104", "A@bad host:104", " "})
  void rejectsInvalidReferences(String input) {
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> NodeRef.parse(input)).extracting(KnifeException::code)
        .isEqualTo(ErrorCode.INVALID_ARGUMENT);
  }
}
