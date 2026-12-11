package io.dcmknife.core.dicom;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.ElementDictionary;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.VR;

/** 把 {@link Attributes} 转成便于 JSON 输出的简单结构，供 find、mwl 和事件输出共用。 */
public final class AttributesJson {

  private AttributesJson() {}

  /**
   * 键为关键字（私有 tag 和未知 tag 用 {@code (gggg,eeee)}）；值为字符串（单值或空值为空串）、字符串列表（多值）
   * 或嵌套的 {@code List<Map>}（序列）。二进制值输出为 {@code <二进制数据 N 字节>}。
   */
  public static Map<String, Object> toSimpleMap(Attributes attrs) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int tag : attrs.tags()) {
      map.put(keyOf(tag), valueOf(attrs, tag));
    }
    return map;
  }

  static String keyOf(int tag) {
    if (((tag >>> 16) & 1) == 0) {
      String keyword = ElementDictionary.keywordOf(tag, null);
      if (keyword != null && !keyword.isEmpty()) {
        return keyword;
      }
    }
    return TagPath.hex(tag);
  }

  private static Object valueOf(Attributes attrs, int tag) {
    VR vr = attrs.getVR(tag);
    if (vr == VR.SQ) {
      Sequence sq = attrs.getSequence(tag);
      List<Map<String, Object>> items = new ArrayList<>();
      if (sq != null) {
        for (Attributes item : sq) {
          items.add(toSimpleMap(item));
        }
      }
      return items;
    }
    if (isBinary(vr)) {
      Object value = attrs.getValue(tag);
      int length = value instanceof byte[] bytes ? bytes.length : -1;
      return length < 0 ? "<二进制数据>" : "<二进制数据 " + length + " 字节>";
    }
    String[] values = attrs.getStrings(tag);
    if (values == null || values.length == 0) {
      return "";
    }
    if (values.length == 1) {
      return values[0] == null ? "" : values[0];
    }
    return Arrays.stream(values).map(v -> v == null ? "" : v).toList();
  }

  /** 是否为二进制类 VR（OB、OW、OF、OD、OL、OV、UN）。 */
  public static boolean isBinary(VR vr) {
    return vr == VR.OB || vr == VR.OW || vr == VR.OF || vr == VR.OD || vr == VR.OL || vr == VR.OV
        || vr == VR.UN;
  }
}
