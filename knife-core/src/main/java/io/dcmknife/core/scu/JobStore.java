package io.dcmknife.core.scu;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.dicom.FileWriteSupport;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 发送任务的记录：{@code data/jobs/<jobId>/job.json} 和逐行追加的 {@code items.jsonl}。每条结果写入后立即 flush，
 * 进程中断后也能据此续传。
 */
public final class JobStore implements AutoCloseable {
  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
  private static final Pattern JOB_ID = Pattern.compile("^\\d{8}-\\d{6}-[0-9a-f]{4}$");
  private static final SecureRandom RANDOM = new SecureRandom();
  static final ObjectMapper MAPPER = new ObjectMapper()
      .registerModule(new JavaTimeModule())
      .registerModule(new SimpleModule()
          .addSerializer(Path.class, new ToStringSerializer(Path.class))
          .addDeserializer(Path.class, new com.fasterxml.jackson.databind.deser.std.FromStringDeserializer<>(
              Path.class) {
            @Override
            protected Path _deserialize(String value, com.fasterxml.jackson.databind.DeserializationContext ctxt) {
              return Path.of(value);
            }
          }))
      .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
      .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .setSerializationInclusion(JsonInclude.Include.NON_NULL);

  private final AppPaths paths;
  private final Map<String, BufferedWriter> writers = new HashMap<>();

  public JobStore(AppPaths paths) {
    this.paths = paths;
  }

  public Job create(NodeSummary node, List<Path> inputs) {
    String stamp = LocalDateTime.now().format(STAMP);
    for (int attempt = 0; attempt < 100; attempt++) {
      String id = stamp + "-" + String.format("%04x", RANDOM.nextInt(0x10000));
      Path dir = paths.jobs().resolve(id);
      if (Files.exists(dir)) {
        continue;
      }
      List<Path> absolute = inputs.stream().map(p -> p.toAbsolutePath().normalize()).toList();
      Job job = new Job(id, node, absolute, Instant.now());
      try {
        Files.createDirectories(dir);
        byte[] json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(job);
        FileWriteSupport.writeAtomically(dir.resolve("job.json"), out -> out.write(json));
        return job;
      } catch (IOException e) {
        throw new KnifeException(ErrorCode.IO_ERROR, "无法创建任务记录：" + e.getMessage(), e);
      }
    }
    throw new KnifeException(ErrorCode.IO_ERROR, "无法生成唯一的任务号");
  }

  public Job load(String jobId) {
    if (jobId == null || !JOB_ID.matcher(jobId).matches()) {
      throw new KnifeException(ErrorCode.JOB_NOT_FOUND, String.valueOf(jobId));
    }
    Path file = paths.jobs().resolve(jobId).resolve("job.json");
    if (!Files.isRegularFile(file)) {
      throw new KnifeException(ErrorCode.JOB_NOT_FOUND, jobId);
    }
    try {
      return MAPPER.readValue(file.toFile(), Job.class);
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "任务记录 " + file + " 无法读取：" + e.getMessage(), e);
    }
  }

  /** 追加一条结果并立即写盘；可以被多个 worker 同时调用。 */
  public synchronized void append(Job job, ItemResult result) {
    try {
      BufferedWriter w = writers.get(job.jobId());
      if (w == null) {
        w = Files.newBufferedWriter(items(job), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
        writers.put(job.jobId(), w);
      }
      w.write(MAPPER.writeValueAsString(result));
      w.write('\n');
      w.flush();
    } catch (IOException e) {
      throw new UncheckedIOException("写任务记录失败", e);
    }
  }

  /** 最近一次结果为 SUCCESS 或 WARNING 的文件。 */
  public synchronized Set<Path> completedPaths(Job job) {
    Map<String, String> last = new HashMap<>();
    Path file = items(job);
    if (Files.exists(file)) {
      try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
        String line;
        while ((line = r.readLine()) != null) {
          if (line.isBlank()) {
            continue;
          }
          try {
            ItemResult item = MAPPER.readValue(line, ItemResult.class);
            last.put(item.path(), item.result());
          } catch (JsonProcessingException e) {
            // 进程中断时最后一行可能写了一半，跳过
          }
        }
      } catch (IOException e) {
        throw new KnifeException(ErrorCode.IO_ERROR, "无法读取 " + file + "：" + e.getMessage(), e);
      }
    }
    Set<Path> done = new HashSet<>();
    last.forEach((path, result) -> {
      if (ItemResult.SUCCESS.equals(result) || ItemResult.WARNING.equals(result)) {
        done.add(Path.of(path));
      }
    });
    return done;
  }

  private Path items(Job job) {
    return paths.jobs().resolve(job.jobId()).resolve("items.jsonl");
  }

  @Override
  public synchronized void close() {
    for (BufferedWriter w : writers.values()) {
      try {
        w.close();
      } catch (IOException e) {
        // 已经 flush 过，忽略关闭错误
      }
    }
    writers.clear();
  }
}
