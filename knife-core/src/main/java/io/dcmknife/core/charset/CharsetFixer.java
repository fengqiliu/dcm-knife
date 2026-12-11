package io.dcmknife.core.charset;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.util.Set;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;

/** 按指定源编码重新解释文本字段，写成 UTF-8（ISO_IR 192）或 GB18030。 */
public final class CharsetFixer {
  private static final Set<String> TARGETS = Set.of(CharsetCandidates.UTF8, CharsetCandidates.GB18030);
  /** 可以有多个值（以反斜杠分隔）的文本 VR；ST、LT、UT 中的反斜杠是普通字符。 */
  private static final Set<VR> MULTI_VALUED = Set.of(VR.SH, VR.LO, VR.PN, VR.UC);

  private CharsetFixer() {}

  /** 返回新的数据集，不修改 {@code ds}。编码名用标准名，见 {@link CharsetCandidates#normalize}。 */
  public static Attributes fix(Attributes ds, String sourceCode, String targetCode) {
    checkCodes(sourceCode, targetCode);
    Attributes result = new Attributes(ds.bigEndian(), ds.size());
    result.setSpecificCharacterSet(CharsetCandidates.dicomValue(targetCode));
    copy(ds, result, sourceCode);
    return result;
  }

  /** 校验源编码是候选编码、目标编码是 ISO_IR 192 或 GB18030，否则报 {@code INVALID_ARGUMENT}。 */
  public static void checkCodes(String sourceCode, String targetCode) {
    if (!TARGETS.contains(targetCode)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
          "目标字符集只能是 ISO_IR 192（utf8）或 GB18030，当前为 " + targetCode);
    }
    if (!CharsetCandidates.ORDER.contains(sourceCode)) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "不支持的源字符集 " + sourceCode);
    }
  }

  private static void copy(Attributes src, Attributes dst, String sourceCode) {
    for (int tag : src.tags()) {
      if (tag == Tag.SpecificCharacterSet) {
        continue;
      }
      VR vr = src.getVR(tag);
      Object value = src.getValue(tag);
      if (value instanceof Sequence sq) {
        Sequence copy = dst.newSequence(tag, sq.size());
        for (Attributes item : sq) {
          Attributes newItem = new Attributes(item.bigEndian(), item.size());
          copy.add(newItem);
          copy(item, newItem, sourceCode);
        }
      } else if (CharsetDiagnoser.TEXT_VRS.contains(vr) && !isEmpty(value)) {
        byte[] raw = value instanceof byte[] b ? b : encoded(src, tag);
        String text = CharsetCandidates.decode(sourceCode, raw);
        String[] values = MULTI_VALUED.contains(vr) ? text.split("\\\\", -1) : new String[] {text};
        dst.setString(tag, vr, values);
      } else {
        dst.setValue(tag, vr, value);
      }
    }
  }

  private static byte[] encoded(Attributes attrs, int tag) {
    try {
      return attrs.getBytes(tag);
    } catch (IOException e) {
      throw new KnifeException(ErrorCode.IO_ERROR, "无法读取 tag 值：" + e.getMessage(), e);
    }
  }

  private static boolean isEmpty(Object value) {
    return value == null || value == org.dcm4che3.data.Value.NULL
        || value instanceof byte[] b && b.length == 0;
  }
}
