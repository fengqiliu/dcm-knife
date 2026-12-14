package io.dcmknife.core.config;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class SettingsStore {
  private final AppPaths paths;

  public SettingsStore(AppPaths paths) {
    this.paths = paths;
  }

  public Settings load() {
    Path file = paths.config().resolve("settings.json");
    if (Files.notExists(file)) {
      return ConfigFiles.withWriteLock(file, () -> {
        if (Files.notExists(file)) {
          ConfigFiles.write(file, Settings.DEFAULTS);
          return Settings.DEFAULTS;
        }
        return read(file);
      });
    }
    return read(file);
  }

  private static Settings read(Path file) {
    var value = ConfigFiles.read(file, SettingsFile.class);
    var defaults = Settings.DEFAULTS;
    try {
      return new Settings(
          value.localAet() == null ? defaults.localAet() : value.localAet(),
          value.storeScpPort() == null ? defaults.storeScpPort() : value.storeScpPort(),
          value.mwlScpPort() == null ? defaults.mwlScpPort() : value.mwlScpPort(),
          value.qrScpPort() == null ? defaults.qrScpPort() : value.qrScpPort(),
          value.commitListenPort());
    } catch (KnifeException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "配置无效 " + file + "，" + e.toError().message(), e);
    }
  }

  private record SettingsFile(String localAet, Integer storeScpPort, Integer mwlScpPort, Integer qrScpPort,
      Integer commitListenPort) {}
}
