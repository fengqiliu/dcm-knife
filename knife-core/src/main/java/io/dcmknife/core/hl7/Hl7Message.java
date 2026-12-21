package io.dcmknife.core.hl7;

import java.util.List;
import java.util.Optional;

/**
 * 一条已解析的消息。取自消息正文的内容只放在带 {@code hl7Path} 的对象里（{@link Field}、
 * {@link Hl7Charset.TextField}），MCP 按这个标记遮蔽。
 *
 * @param type MSH-9，缺少时为 null
 * @param controlId MSH-10，缺少时为 null
 * @param version MSH-12，缺少时为 null
 */
public record Hl7Message(String type, String controlId, String version, Hl7Charset charset,
    List<Finding> findings, List<Segment> segments) {
  /** 不是有效段的行使用的段名；整行作为 {@code ???-0} 的值。 */
  public static final String INVALID_SEGMENT = "???";

  /** 一个段；{@code index} 是同名段中的序号，从 1 起。只含非空字段。 */
  public record Segment(String name, int index, List<Field> fields) {}

  /**
   * 一个字段，组件、重复和转义序列保持原文。
   *
   * @param hl7Path 位置，如 {@code PID-5}
   * @param name 中文名，未收录时为 null
   */
  public record Field(String hl7Path, String name, String value) {}

  /** 消息结构上的问题；说明中不含字段值。 */
  public record Finding(String code, String messageZh) {}

  /** 第一个匹配字段的值。 */
  public Optional<String> value(String hl7Path) {
    return segments.stream().flatMap(s -> s.fields().stream()).filter(f -> f.hl7Path().equals(hl7Path))
        .map(Field::value).findFirst();
  }
}
