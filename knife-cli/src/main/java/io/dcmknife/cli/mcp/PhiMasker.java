package io.dcmknife.cli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.dcmknife.core.hl7.Hl7Charset;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.dcm4che3.data.ElementDictionary;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;

/**
 * 遮蔽返回给模型的结构化结果中的患者身份信息（就地修改）。
 *
 * <ul>
 *   <li>dump 的数据集元素（含 {@code vr}、{@code values}）：VR 为 PN 或关键字在清单中时，值替换为 {@code ***}
 *       （保留个数）；OtherPatientIDsSequence 的内容全部替换。
 *   <li>以清单关键字或 PN 关键字命名的字段（find 结果、事件中的 patientId 等，名字不区分大小写）：值替换为
 *       {@code ***}，数组和嵌套对象逐项替换。
 *   <li>字符集诊断字段（含 {@code rawHex}、{@code decodings}）：被遮蔽的字段只保留结论（{@code validIn} 等），
 *       {@code rawHex} 换成 {@code ***（N 字节）}，各候选解码文本换成 {@code ***}。字段仍在，结果仍符合 schema。
 *   <li>HL7 消息的内容（含 {@code hl7Path} 的对象）：除 MSH 中用于路由和识别消息的字段外（这些字段含非 ASCII 字符时也遮蔽），{@code value} 换成
 *       {@code ***}，编码诊断的 {@code rawHex}、{@code decodings} 按字符集诊断字段的方式处理。
 *   <li>收到的影像路径（{@code file_stored} 事件的 {@code path}、get 结果的 {@code storedFiles}）：收图目录按
 *       {@code <根>/<患者ID>/<检查UID>/<序列UID>/<实例UID>.dcm} 存放，患者 ID 这一级目录名替换为 {@code ***}。
 * </ul>
 *
 * <p>其他文件路径、私有 tag 和自由文本中的身份信息不在遮蔽范围内。
 */
final class PhiMasker {
  static final String MASK = "***";

  private static final List<String> LISTED = List.of("PatientID", "OtherPatientIDs", "OtherPatientIDsSequence",
      "IssuerOfPatientID", "PatientBirthDate", "PatientBirthTime", "PatientAddress", "PatientTelephoneNumbers",
      "PatientMotherBirthName", "MilitaryRank", "MedicalRecordLocator", "EthnicGroup", "PatientComments");

  /** 清单中的关键字（小写），以及字典中全部 VR 为 PN 的关键字。 */
  private static final Set<String> KEYWORDS = keywords();
  /** 不遮蔽的 HL7 字段：发送和接收方、消息时间、类型、控制 ID、处理 ID、版本、字符集，以及两个分隔符定义。 */
  private static final Set<String> HL7_VISIBLE = Set.of("MSH-1", "MSH-2", "MSH-3", "MSH-4", "MSH-5", "MSH-6",
      "MSH-7", "MSH-9", "MSH-10", "MSH-11", "MSH-12", "MSH-18");
  private static final List<String> HL7_HEADER_KEYS = List.of("type", "controlId", "version");
  /** 内容全部遮蔽的序列。 */
  private static final String WHOLE_SEQUENCE = "otherpatientidssequence";

  private PhiMasker() {}

  private static Set<String> keywords() {
    Set<String> out = new HashSet<>();
    LISTED.forEach(k -> out.add(k.toLowerCase(Locale.ROOT)));
    ElementDictionary dict = ElementDictionary.getStandardElementDictionary();
    for (Field f : Tag.class.getFields()) {
      if (f.getType() == int.class && Modifier.isStatic(f.getModifiers())) {
        try {
          if (dict.vrOf(f.getInt(null)) == VR.PN) {
            out.add(f.getName().toLowerCase(Locale.ROOT));
          }
        } catch (IllegalAccessException e) {
          // 不会发生：public 常量
        }
      }
    }
    return Set.copyOf(out);
  }

  /** 遮蔽 {@code root} 中的身份信息，返回是否有改动。 */
  static boolean mask(JsonNode root) {
    return walk(root);
  }

  static boolean sensitiveKeyword(String keyword) {
    if (keyword == null) {
      return false;
    }
    // 字符集诊断中嵌套字段的关键字形如 OtherPatientIDsSequence[0].PatientID
    for (String part : keyword.split("\\.")) {
      String bare = part.replaceAll("\\[\\d+]$", "").toLowerCase(Locale.ROOT);
      if (KEYWORDS.contains(bare)) {
        return true;
      }
    }
    return false;
  }

  private static boolean sensitive(ObjectNode element) {
    return "PN".equals(element.path("vr").asText()) || sensitiveKeyword(element.path("keyword").asText(null));
  }

  private static boolean walk(JsonNode node) {
    boolean changed = false;
    if (node instanceof ObjectNode obj) {
      if (obj.path("vr").isTextual() && obj.path("values").isArray() && sensitive(obj)) {
        changed |= replace(obj, "values");
        if (WHOLE_SEQUENCE.equals(obj.path("keyword").asText().toLowerCase(Locale.ROOT))) {
          changed |= maskElementValues(obj.path("items"));
        }
      }
      if (obj.path("hl7Path").isTextual() && !hl7Visible(obj)) {
        if (obj.has("value")) {
          changed |= replace(obj, "value");
        }
        if (obj.has("rawHex")) {
          changed |= maskCharsetField(obj);
        }
      }
      // HL7 消息和事件：类型、控制 ID、版本取自 MSH，残缺的消息可能把其他字段错位到这里
      for (String key : obj.has("controlId") || obj.has("segments") ? HL7_HEADER_KEYS : List.<String>of()) {
        if (obj.path(key).isTextual() && !plainAscii(obj.path(key).asText())) {
          changed |= replace(obj, key);
        }
      }
      if (obj.has("verdict") && obj.path("declared").isTextual()
          && obj.has("used") && !Hl7Charset.recognized(obj.path("declared").asText())) {
        changed |= replace(obj, "declared");
      }
      if (obj.has("rawHex") && obj.path("decodings").isObject() && sensitive(obj)) {
        changed |= maskCharsetField(obj);
      }
      if ("file_stored".equals(obj.path("event").asText()) && obj.path("path").isTextual()) {
        changed |= maskReceivedPath(obj, "path");
      }
      if (obj.path("storedFiles") instanceof ArrayNode stored) {
        for (int i = 0; i < stored.size(); i++) {
          String before = stored.get(i).asText();
          String after = maskPatientSegment(before);
          if (!after.equals(before)) {
            stored.set(i, TextNode.valueOf(after));
            changed = true;
          }
        }
      }
      List<Map.Entry<String, JsonNode>> fields = new ArrayList<>();
      obj.fields().forEachRemaining(fields::add);
      for (Map.Entry<String, JsonNode> f : fields) {
        if (KEYWORDS.contains(f.getKey().toLowerCase(Locale.ROOT))) {
          changed |= replace(obj, f.getKey());
        } else {
          changed |= walk(f.getValue());
        }
      }
    } else if (node instanceof ArrayNode arr) {
      for (JsonNode item : arr) {
        changed |= walk(item);
      }
    }
    return changed;
  }

  /** 可见字段的内容也要像消息头：只含 ASCII，MSH-18 须是编码名。 */
  private static boolean hl7Visible(ObjectNode field) {
    String path = field.path("hl7Path").asText();
    if (!HL7_VISIBLE.contains(path) || field.has("rawHex")) {
      return false;
    }
    String value = field.path("value").asText();
    return plainAscii(value) && (!path.equals("MSH-18") || Hl7Charset.recognized(value.replace("~", "")));
  }

  private static boolean plainAscii(String value) {
    return value.chars().allMatch(c -> c >= ' ' && c < 0x7F);
  }

  private static boolean maskReceivedPath(ObjectNode obj, String name) {
    String before = obj.path(name).asText();
    String after = maskPatientSegment(before);
    if (after.equals(before)) {
      return false;
    }
    obj.put(name, after);
    return true;
  }

  /** 把收图路径倒数第四级（患者 ID 目录）替换为 ***；层级不够时原样返回。两种分隔符都识别。 */
  static String maskPatientSegment(String path) {
    int end = path.length();
    for (int level = 0; level < 3; level++) {
      end = lastSeparator(path, end - 1);
      if (end < 0) {
        return path;
      }
    }
    int start = lastSeparator(path, end - 1);
    if (start < 0) {
      return path;
    }
    return path.substring(0, start + 1) + MASK + path.substring(end);
  }

  private static int lastSeparator(String s, int from) {
    for (int i = from; i >= 0; i--) {
      char c = s.charAt(i);
      if (c == '/' || c == '\\') {
        return i;
      }
    }
    return -1;
  }

  /** 序列条目中全部 dump 元素的值替换为 ***，元素结构（tag、vr、length）保留。 */
  private static boolean maskElementValues(JsonNode node) {
    boolean changed = false;
    if (node instanceof ObjectNode obj) {
      if (obj.path("values").isArray()) {
        changed |= replace(obj, "values");
      }
      changed |= maskElementValues(obj.path("items"));
    } else if (node instanceof ArrayNode arr) {
      for (JsonNode item : arr) {
        changed |= maskElementValues(item);
      }
    }
    return changed;
  }

  private static boolean maskCharsetField(ObjectNode field) {
    boolean changed = false;
    String raw = field.path("rawHex").asText();
    if (!raw.startsWith(MASK)) {
      int bytes = raw.isBlank() ? 0 : raw.strip().split("\\s+").length;
      field.put("rawHex", MASK + "（" + bytes + " 字节）");
      changed = true;
    }
    return changed | replace(field, "decodings");
  }

  /** 把字段的值（含数组和嵌套对象中的全部标量）替换为 ***。 */
  private static boolean replace(ObjectNode parent, String name) {
    JsonNode before = parent.get(name);
    JsonNode after = masked(before);
    if (after.equals(before)) {
      return false;
    }
    parent.set(name, after);
    return true;
  }

  private static JsonNode masked(JsonNode n) {
    if (n instanceof ArrayNode arr) {
      ArrayNode out = arr.arrayNode();
      arr.forEach(item -> out.add(masked(item)));
      return out;
    }
    if (n instanceof ObjectNode obj) {
      ObjectNode out = obj.objectNode();
      obj.fields().forEachRemaining(f -> out.set(f.getKey(), masked(f.getValue())));
      return out;
    }
    if (n == null || n.isNull()) {
      return n == null ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : n;
    }
    return TextNode.valueOf(MASK);
  }
}
