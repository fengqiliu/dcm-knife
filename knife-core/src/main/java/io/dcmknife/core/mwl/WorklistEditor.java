package io.dcmknife.core.mwl;

import io.dcmknife.core.dicom.FileWriteSupport;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** 编辑原始预约记录，避免把查询时自动生成的 UID 写回文件。 */
public final class WorklistEditor {
  public record Document(String revision, List<WorklistEntry> entries) {}

  private WorklistEditor() {}

  public static Document open(Path path) {
    checkName(path);
    try {
      if (Files.notExists(path)) {
        return new Document("new", List.of());
      }
      String text = Files.readString(path, StandardCharsets.UTF_8);
      return new Document(revision(text), new WorklistSource(path).parse(text));
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法读取工作列表 " + path, e);
    }
  }

  public static List<WorklistEntry> parseImport(String format, String text) {
    if (!("json".equals(format) || "csv".equals(format)) || text == null || text.isBlank()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请选择非空的 JSON 或 CSV 工作列表");
    }
    try {
      return new WorklistSource(Path.of("import." + format)).parse(text);
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "无法解析工作列表", e);
    }
  }

  public static synchronized Document save(Path path, Document draft) {
    if (draft == null || draft.entries() == null || draft.entries().stream().anyMatch(Objects::isNull)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "缺少有效的工作列表记录");
    }
    if (!open(path).revision().equals(draft.revision())) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "文件已变更，请重新打开工作列表后再编辑");
    }
    try {
      byte[] bytes = new WorklistSource(path).encode(draft.entries());
      FileWriteSupport.writeAtomically(path, out -> out.write(bytes));
      return new Document(revision(new String(bytes, StandardCharsets.UTF_8)), draft.entries());
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法保存工作列表 " + path, e);
    }
  }

  private static void checkName(Path path) {
    String name = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase(Locale.ROOT);
    if (!name.endsWith(".json") && !name.endsWith(".csv")) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "工作列表路径须以 .json 或 .csv 结尾");
    }
  }

  private static String revision(String text) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
