package io.dcmknife.core.mwl;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.csv.CsvMapper;
import com.fasterxml.jackson.dataformat.csv.CsvSchema;
import io.dcmknife.core.dicom.FileWriteSupport;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.util.UIDUtils;

/**
 * 工作列表数据文件（.json 为 WorklistEntry 数组；.csv 为 UTF-8，可带 BOM，表头为字段名）。每次取数据时检查文件
 * 修改时间，有变化就重新加载，所以服务端运行时可以直接编辑文件。
 */
public final class WorklistSource {
  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .enable(SerializationFeature.INDENT_OUTPUT);
  private static final CsvMapper CSV = new CsvMapper();

  private final Path file;
  private FileTime loadedAt;
  private List<Attributes> cached = List.of();

  public WorklistSource(Path file) {
    this.file = file;
  }

  public Path file() {
    return file;
  }

  public synchronized List<Attributes> entries() {
    if (!Files.isRegularFile(file)) {
      throw new KnifeException(ErrorCode.FILE_NOT_FOUND, "工作列表数据文件 " + file);
    }
    try {
      FileTime mtime = Files.getLastModifiedTime(file);
      if (!mtime.equals(loadedAt)) {
        cached = load().stream().map(e -> withStudyUid(e).toAttributes()).toList();
        loadedAt = mtime;
      }
      return cached;
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "读取 " + file + " 失败：" + e.getMessage(), e);
    }
  }

  private List<WorklistEntry> load() throws IOException {
    return parse(Files.readString(file, StandardCharsets.UTF_8));
  }

  List<WorklistEntry> parse(String text) throws IOException {
    if (text.startsWith("﻿")) {
      text = text.substring(1);
    }
    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
    if (name.endsWith(".csv")) {
      return loadCsv(text);
    }
    if (name.endsWith(".json")) {
      try {
        List<WorklistEntry> entries = JSON.readerFor(new TypeReference<List<WorklistEntry>>() {})
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(text);
        if (entries == null || entries.stream().anyMatch(java.util.Objects::isNull)) {
          throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "工作列表须为不含 null 的对象数组：" + file);
        }
        return entries;
      } catch (JsonProcessingException e) {
        throw invalid(e);
      }
    }
    throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "工作列表数据文件只支持 .json 或 .csv：" + file);
  }

  byte[] encode(List<WorklistEntry> entries) throws IOException {
    if (file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv")) {
      CsvSchema schema = CSV.schemaFor(WorklistEntry.class).withHeader();
      return CSV.writer(schema).writeValueAsBytes(entries);
    }
    return JSON.writeValueAsBytes(entries);
  }

  private List<WorklistEntry> loadCsv(String text) throws IOException {
    CsvSchema schema = CsvSchema.emptySchema().withHeader();
    List<WorklistEntry> entries = new ArrayList<>();
    try (Reader reader = new StringReader(text);
        MappingIterator<WorklistEntry> it = CSV.readerFor(WorklistEntry.class).with(schema)
            .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValues(reader)) {
      while (it.hasNextValue()) {
        entries.add(it.nextValue());
      }
    } catch (JsonProcessingException e) {
      throw invalid(e);
    } catch (RuntimeException e) {
      if (e.getCause() instanceof JsonProcessingException j) {
        throw invalid(j);
      }
      throw e;
    }
    return entries;
  }

  private KnifeException invalid(JsonProcessingException e) {
    JsonLocation loc = e.getLocation();
    String where = loc == null || loc.getLineNr() < 0 ? ""
        : "第 " + loc.getLineNr() + " 行第 " + loc.getColumnNr() + " 列：";
    return new KnifeException(ErrorCode.INVALID_ARGUMENT,
        "工作列表数据文件 " + file + " 格式错误，" + where + e.getOriginalMessage(), e);
  }

  private static WorklistEntry withStudyUid(WorklistEntry e) {
    if (!WorklistEntry.blank(e.studyInstanceUid())) {
      return e;
    }
    String seed = (e.accessionNumber() == null ? "" : e.accessionNumber())
        + (e.patientId() == null ? "" : e.patientId());
    return e.withStudyInstanceUid(UIDUtils.createNameBasedUID(seed.getBytes(StandardCharsets.UTF_8)));
  }

  /** 写入 3 条示例数据（中文姓名、CT 和 MR、今天的日期）。 */
  public static void writeSample(Path target) {
    String today = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
    List<WorklistEntry> sample = List.of(
        new WorklistEntry("张三", "P0001", "19800101", "M", "ACC0001", "RP0001", "胸部 CT 平扫", null, "李医生",
            "CT01", "CT", today, "090000", "SPS0001", "胸部平扫", null),
        new WorklistEntry("王芳", "P0002", "19921224", "F", "ACC0002", "RP0002", "头颅 CT", null, "李医生",
            "CT01", "CT", today, "100000", "SPS0002", "头颅平扫", null),
        new WorklistEntry("ZHAO^LEI", "P0003", "19750615", "M", "ACC0003", "RP0003", "腰椎 MR", null, "陈医生",
            "MR01", "MR", today, "143000", "SPS0003", "腰椎 MR 平扫", null));
    try {
      byte[] json = JSON.writeValueAsBytes(sample);
      FileWriteSupport.writeAtomically(target, out -> out.write(json));
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "写入示例数据 " + target + " 失败：" + e.getMessage(), e);
    }
  }
}
