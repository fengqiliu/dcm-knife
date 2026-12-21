package io.dcmknife.core.hl7;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 从文件中取出 HL7 v2 消息。段分隔符统一为 CR，去掉 BOM、空行、MLLP 封包字符和批量封套（FHS、BHS、BTS、FTS），
 * 其余字节不变。CR、LF 和封包字符不会是 GBK、GB18030、UTF-8 汉字的组成字节，可以按字节处理。
 */
public final class Hl7Files {
  /** 单个文件和单条消息的上限。 */
  public static final int MAX_BYTES = 16 * 1024 * 1024;

  private static final Set<String> ENVELOPES = Set.of("FHS", "BHS", "BTS", "FTS");
  private static final byte START_BLOCK = 0x0B;
  private static final byte END_BLOCK = 0x1C;

  private Hl7Files() {}

  /** 读取文件中的全部消息；不是 HL7 时报 {@code NOT_HL7}。 */
  public static List<byte[]> read(Path file) {
    if (Files.isDirectory(file)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, file + " 是目录，请指定 HL7 消息文件");
    }
    if (!Files.isRegularFile(file)) {
      throw new KnifeException(ErrorCode.FILE_NOT_FOUND, file.toString());
    }
    try {
      if (Files.size(file) > MAX_BYTES) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, file + " 超过 " + MAX_BYTES / 1024 / 1024 + " MiB");
      }
      return split(Files.readAllBytes(file));
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法读取 " + file, e);
    } catch (KnifeException e) {
      if (e.code() == ErrorCode.NOT_HL7) {
        throw new KnifeException(ErrorCode.NOT_HL7, file.toString());
      }
      throw e;
    }
  }

  /** 拆出每条消息：段间为 CR，末尾一个 CR。没有 MSH 段，或 MSH 之前有其他内容时报 {@code NOT_HL7}。 */
  public static List<byte[]> split(byte[] content) {
    List<byte[]> messages = new ArrayList<>();
    ByteArrayOutputStream current = null;
    for (byte[] line : lines(content)) {
      String name = new String(line, 0, Math.min(3, line.length), StandardCharsets.ISO_8859_1);
      if (ENVELOPES.contains(name)) {
        continue;
      }
      if (startsMessage(line, name)) {
        if (current != null) {
          messages.add(current.toByteArray());
        }
        current = new ByteArrayOutputStream();
      } else if (current == null) {
        throw new KnifeException(ErrorCode.NOT_HL7, null);
      }
      current.writeBytes(line);
      current.write('\r');
    }
    if (current == null) {
      throw new KnifeException(ErrorCode.NOT_HL7, null);
    }
    messages.add(current.toByteArray());
    return messages;
  }

  private static boolean startsMessage(byte[] line, String name) {
    return name.equals("MSH") && line.length > 4 && line[3] > ' ' && !Character.isLetterOrDigit(line[3]);
  }

  /**
   * 非空的行。CR 和封包字符总是分段；LF 紧跟在 CR 之后时忽略。单独的 LF 有两种可能：以 LF 分段的文件，或 CR 分段的消息中
   * 字段内的换行。只有内容确实以 CR 分段（CR 之后是另一个段），且 LF 之后不是段的开头时，才当作字段内的换行。
   * MLLP 结尾的 {@code 0x1C 0x0D} 和文件末尾的 CR 不能说明以 CR 分段。
   */
  private static List<byte[]> lines(byte[] content) {
    int start = content.length >= 3 && content[0] == (byte) 0xEF && content[1] == (byte) 0xBB
        && content[2] == (byte) 0xBF ? 3 : 0;
    int header = new String(content, StandardCharsets.ISO_8859_1).indexOf("MSH");
    byte separator = header >= 0 && header + 3 < content.length ? content[header + 3] : (byte) '|';
    boolean crSeparated = false;
    for (int i = start; i < content.length && !crSeparated; i++) {
      crSeparated = content[i] == '\r' && (i == 0 || content[i - 1] != END_BLOCK)
          && startsSegment(content, content.length > i + 1 && content[i + 1] == '\n' ? i + 2 : i + 1, separator);
    }
    List<byte[]> lines = new ArrayList<>();
    var line = new ByteArrayOutputStream();
    for (int i = start; i < content.length; i++) {
      byte b = content[i];
      boolean lineFeedEnds = b == '\n' && (!crSeparated || i == start || content[i - 1] == '\r'
          || i + 1 == content.length || content[i + 1] == END_BLOCK || startsSegment(content, i + 1, separator));
      if (b == '\r' || b == START_BLOCK || b == END_BLOCK || lineFeedEnds) {
        add(lines, line);
      } else {
        line.write(b);
      }
    }
    add(lines, line);
    return lines;
  }

  private static boolean startsSegment(byte[] content, int at, byte separator) {
    if (at + 3 >= content.length || content[at] < 'A' || content[at] > 'Z' || content[at + 3] != separator) {
      return false;
    }
    for (int i = at + 1; i < at + 3; i++) {
      if ((content[i] < 'A' || content[i] > 'Z') && (content[i] < '0' || content[i] > '9')) {
        return false;
      }
    }
    return true;
  }

  private static void add(List<byte[]> lines, ByteArrayOutputStream line) {
    if (!line.toString(StandardCharsets.ISO_8859_1).isBlank()) {
      lines.add(line.toByteArray());
    }
    line.reset();
  }
}
