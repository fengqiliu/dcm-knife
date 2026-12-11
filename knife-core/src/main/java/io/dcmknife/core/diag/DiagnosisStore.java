package io.dcmknife.core.diag;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.dcmknife.core.config.AppPaths;
import io.dcmknife.core.dicom.FileWriteSupport;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/** 把诊断报告保存为 {@code logs/diagnosis/<yyyyMMdd>/<HHmmss>-<id前8位>.json}。 */
public class DiagnosisStore {
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HHmmss");
  private static final ObjectMapper MAPPER = new ObjectMapper()
      .registerModule(new JavaTimeModule())
      .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
      .enable(SerializationFeature.INDENT_OUTPUT)
      .setSerializationInclusion(JsonInclude.Include.NON_NULL);

  private final AppPaths paths;

  public DiagnosisStore(AppPaths paths) {
    this.paths = paths;
  }

  public Path save(AssociationReport report) {
    LocalDateTime t = LocalDateTime.ofInstant(report.startedAt(), ZoneId.systemDefault());
    Path file = paths.diagnosis().resolve(t.format(DAY))
        .resolve(t.format(TIME) + "-" + report.id().substring(0, 8) + ".json");
    try {
      byte[] json = MAPPER.writeValueAsBytes(report);
      FileWriteSupport.writeAtomically(file, out -> out.write(json));
      return file;
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "保存诊断报告失败：" + e.getMessage(), e);
    }
  }
}
