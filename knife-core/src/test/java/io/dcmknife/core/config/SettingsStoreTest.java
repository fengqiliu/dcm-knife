package io.dcmknife.core.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SettingsStoreTest {
  @Test
  void persistsDefaultsAndLoadsOverrides(@TempDir Path temp) throws Exception {
    var paths = AppPaths.resolve(temp, null);
    var store = new SettingsStore(paths);
    assertThat(store.load()).isEqualTo(new Settings("DCMKNIFE", 11112, 11113, 11114));
    Path file = paths.config().resolve("settings.json");
    assertThat(Files.readString(file)).contains("DCMKNIFE", "11112", "11113", "11114");
    Files.writeString(file, "{\"localAet\":\"QA\",\"storeScpPort\":104}");
    assertThat(store.load()).isEqualTo(new Settings("QA", 104, 11113, 11114));
    Files.writeString(file, "{\"storeScpPort\":0}");
    assertThatExceptionOfType(KnifeException.class)
        .isThrownBy(store::load).extracting(KnifeException::code).isEqualTo(ErrorCode.IO_ERROR);
  }
}
