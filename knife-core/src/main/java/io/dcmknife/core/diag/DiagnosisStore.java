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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** 把诊断报告保存为 {@code logs/diagnosis/<yyyyMMdd>/<HHmmss>-<id前8位>.json}。 */
public class DiagnosisStore {
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HHmmss");
  private static final ObjectMapper MAPPER = new ObjectMapper()
      .registerModule(new JavaTimeModule())
      .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
      .enable(SerializationFeature.INDENT_OUTPUT)
      .setSerializationInclusion(JsonInclude.Include.NON_NULL);

  private static final Pattern KEY = Pattern.compile("[0-9]{8}-[0-9]{6}-[0-9a-f]{8}");
  private final AppPaths paths;

  /** 诊断报告所在的便携目录。 */
  public AppPaths paths() {
    return paths;
  }

  public DiagnosisStore(AppPaths paths) {
    this.paths = paths;
  }

  public record Filter(LocalDate from, LocalDate to, String aet, AssociationReport.Direction direction,
      AssociationReport.Outcome outcome) {
    boolean matches(AssociationReport report) {
      LocalDate date = report.startedAt().atZone(ZoneId.systemDefault()).toLocalDate();
      return (from == null || !date.isBefore(from)) && (to == null || !date.isAfter(to))
          && (direction == null || direction == report.direction())
          && (outcome == null || outcome == report.outcome())
          && (aet == null || aet.isBlank() || contains(report.local()) || contains(report.remote()));
    }

    private boolean contains(AssociationReport.Endpoint endpoint) {
      return endpoint != null && endpoint.aet() != null
          && endpoint.aet().toUpperCase(Locale.ROOT).contains(aet.strip().toUpperCase(Locale.ROOT));
    }
  }

  public record Summary(String key, Instant startedAt, AssociationReport.Direction direction,
      AssociationReport.Endpoint local, AssociationReport.Endpoint remote, AssociationReport.Outcome outcome,
      long totalMs, int accepted, int proposed) {}
  public record Page(List<Summary> items, int total, int skipped, int page, int size) {}

  public Page history(Filter filter, int page, int size) {
    if (page < 1 || size < 1 || size > 100
        || filter.from() != null && filter.to() != null && filter.from().isAfter(filter.to())) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请检查起止日期、页码及每页条数（1–100）");
    }
    var matches = new ArrayList<Summary>();
    int skipped = 0;
    Path root = paths.diagnosis();
    try (var files = Files.find(root, 2, (path, attrs) -> attrs.isRegularFile()
        && path.getParent().getParent().equals(root) && path.toString().endsWith(".json"))) {
      var iterator = files.iterator();
      while (iterator.hasNext()) {
        Path path = iterator.next();
        String name = path.getFileName().toString();
        String key = path.getParent().getFileName() + "-" + name.substring(0, name.length() - 5);
        if (!KEY.matcher(key).matches()) {
          continue;
        }
        try {
          var report = read(path);
          if (filter.matches(report)) {
            var pcs = report.presentationContexts();
            int accepted = (int) pcs.stream().filter(pc -> "ACCEPTED".equals(pc.result())).count();
            matches.add(new Summary(key, report.startedAt(), report.direction(), report.local(), report.remote(),
                report.outcome(), report.timings().totalMs(), accepted, pcs.size()));
          }
        } catch (IOException e) {
          skipped++;
        }
      }
    } catch (IOException | UncheckedIOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法浏览诊断目录，请检查读取权限", e);
    }
    matches.sort(Comparator.comparing(Summary::startedAt).reversed().thenComparing(Summary::key));
    int start = (int) Math.min((long) (page - 1) * size, matches.size());
    return new Page(List.copyOf(matches.subList(start, Math.min(start + size, matches.size()))),
        matches.size(), skipped, page, size);
  }

  public AssociationReport detail(String key) {
    if (key == null || !KEY.matcher(key).matches()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "诊断报告编号无效，请重新选择记录");
    }
    Path day = paths.diagnosis().resolve(key.substring(0, 8));
    Path file = day.resolve(key.substring(9) + ".json");
    if (!Files.isDirectory(day, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new KnifeException(ErrorCode.FILE_NOT_FOUND, "诊断报告不存在，请刷新列表");
    }
    try {
      return read(file);
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "诊断报告损坏或不可读，请检查原文件", e);
    }
  }

  private static AssociationReport read(Path file) throws IOException {
    var report = MAPPER.readValue(file.toFile(), AssociationReport.class);
    if (report == null || report.id() == null || report.startedAt() == null || report.timings() == null
        || report.direction() == null || report.outcome() == null) {
      throw new IOException("缺少诊断字段");
    }
    return report;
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
