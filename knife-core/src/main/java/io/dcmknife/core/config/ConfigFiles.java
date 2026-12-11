package io.dcmknife.core.config;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.function.Supplier;

final class ConfigFiles {
  private static final JsonMapper JSON = JsonMapper.builder()
      .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
      .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
      .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
      .build();

  private ConfigFiles() {}

  static <T> T read(Path file, Class<T> type) {
    try (var in = Files.newInputStream(file)) {
      T value = JSON.readValue(in, type);
      if (value == null) {
        throw new KnifeException(ErrorCode.IO_ERROR, "配置内容为空 " + file);
      }
      return value;
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法读取配置 " + file, e);
    }
  }

  static void write(Path file, Object value) {
    try {
      Path temporary = Files.createTempFile(file.getParent(), "." + file.getFileName(), ".tmp");
      try {
        try (var out = Files.newOutputStream(temporary)) {
          JSON.writerWithDefaultPrettyPrinter().writeValue(out, value);
        }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } finally {
        Files.deleteIfExists(temporary);
      }
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法保存配置 " + file, e);
    }
  }

  // The JVM monitor prevents overlapping FileLocks within one process.
  static synchronized <T> T withWriteLock(Path file, Supplier<T> operation) {
    Path lockFile = file.resolveSibling("." + file.getFileName() + ".lock");
    try (var channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        var lock = channel.lock()) {
      return operation.get();
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法锁定配置 " + file, e);
    }
  }
}
