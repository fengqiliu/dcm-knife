package io.dcmknife.core.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NodeStoreTest {
  @Test
  void roundTripsChinesePathAndDescriptionAndReplacesOnlyWithForce(@TempDir Path temp) {
    var paths = AppPaths.resolve(temp.resolve("影像 数据"), null);
    var store = new NodeStore(paths);
    var initial = new Node("pacs", "PACS", "10.0.0.1", 104, false, "测试节点", null);
    var replacement = new Node("pacs", "ARCHIVE", "10.0.0.2", 65535, true, null, null);
    assertThat(store.list()).isEmpty();
    store.add(initial, false);
    assertThat(new NodeStore(paths).find("pacs")).contains(initial);
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> store.add(replacement, false)).extracting(KnifeException::code)
        .isEqualTo(ErrorCode.NODE_EXISTS);
    store.add(replacement, true);
    assertThat(store.list()).containsExactly(replacement);
    assertThat(store.remove("pacs")).isEqualTo(replacement);
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> store.remove("pacs")).extracting(KnifeException::code)
        .isEqualTo(ErrorCode.NODE_NOT_FOUND);
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "{\"version\":2,\"nodes\":[]}",
      "{\"version\":1,\"nodes\":[{\"name\":\"pacs\",\"aet\":\"PACS\",\"host\":\"localhost\",\"port\":104}]}"
  })
  void invalidOrUnsupportedConfigurationIsPreserved(String contents, @TempDir Path temp) throws Exception {
    var paths = AppPaths.resolve(temp, null);
    var store = new NodeStore(paths);
    Path file = paths.config().resolve("nodes.json");
    Files.writeString(file, contents);
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(() -> store.add(node(1), true)).extracting(KnifeException::code)
        .isEqualTo(ErrorCode.IO_ERROR);
    assertThat(Files.readString(file)).isEqualTo(contents);
  }

  @Test
  void concurrentStoresKeepBothUpdates(@TempDir Path temp) throws Exception {
    var paths = AppPaths.resolve(temp, null);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var first = executor.submit(() -> new NodeStore(paths).add(node(1), false));
      var second = executor.submit(() -> new NodeStore(paths).add(node(2), false));
      first.get();
      second.get();
    }
    assertThat(new NodeStore(paths).list()).containsExactlyInAnyOrder(node(1), node(2));
  }

  private static Node node(int n) {
    return new Node("pacs" + n, "PACS", "localhost", 104, false, null, null);
  }
}
