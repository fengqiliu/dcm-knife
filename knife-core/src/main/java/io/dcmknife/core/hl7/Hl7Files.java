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

  /** 非空的行。内容含 CR 时只按 CR（及紧随的 LF）分段，单独的 LF 是字段内的换行；不含 CR 时按 LF 分段。 */
  private static List<byte[]> lines(byte[] content) {
    boolean bom = content.length >= 3 && content[0] == (byte) 0xEF && content[1] == (byte) 0xBB
        && content[2] == (byte) 0xBF;
    boolean hasCr = false;
    for (byte b : content) {
      hasCr |= b == '\r';
    }
    List<byte[]> lines = new ArrayList<>();
    var line = new ByteArrayOutputStream();
    byte previous = 0;
    for (int i = bom ? 3 : 0; i < content.length; i++) {
      byte b = content[i];
      if (b == (hasCr ? '\r' : '\n')) {
        add(lines, line);
      } else if (b != START_BLOCK && b != END_BLOCK && !(b == '\n' && previous == '\r')) {
        line.write(b);
      }
      previous = b;
    }
    add(lines, line);
    return lines;
  }

  private static void add(List<byte[]> lines, ByteArrayOutputStream line) {
    if (!line.toString(StandardCharsets.ISO_8859_1).isBlank()) {
      lines.add(line.toByteArray());
    }
    line.reset();
  }
}
