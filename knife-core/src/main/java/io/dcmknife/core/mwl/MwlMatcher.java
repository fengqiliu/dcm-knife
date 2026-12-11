package io.dcmknife.core.mwl;

import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;

/**
 * 工作列表匹配：按 DICOM 规则（通配符、日期区间、序列匹配），人名不区分大小写，没有值的属性不匹配非通用键。
 *
 * <p>SpecificCharacterSet 只描述编码，不参与匹配：键里带了它时，给条目的副本设成同样的值（条目的值都是已解码的
 * 字符串，不受影响），而不是去改键——键的值是原始字节，改了字符集会解码错。
 */
final class MwlMatcher {
  private MwlMatcher() {}

  static boolean matches(Attributes entry, Attributes keys) {
    Attributes e = entry;
    if (keys.contains(Tag.SpecificCharacterSet)) {
      e = new Attributes(entry);
      String[] cs = keys.getStrings(Tag.SpecificCharacterSet);
      if (cs == null) {
        e.setNull(Tag.SpecificCharacterSet, VR.CS);
      } else {
        e.setString(Tag.SpecificCharacterSet, VR.CS, cs);
      }
    }
    return e.matches(keys, true, false);
  }
}
