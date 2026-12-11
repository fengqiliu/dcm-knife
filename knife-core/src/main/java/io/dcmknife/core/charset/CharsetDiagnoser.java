package io.dcmknife.core.charset;

import io.dcmknife.core.charset.CharsetReport.Field;
import io.dcmknife.core.charset.CharsetReport.Verdict;
import io.dcmknife.core.dicom.DicomFileInfo;
import io.dcmknife.core.dicom.DicomFiles;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.ElementDictionary;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.SpecificCharacterSet;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomInputStream;

/** 对比 (0008,0005) 的声明与文本字段的实际字节，判断字符集是否一致。 */
public final class CharsetDiagnoser {
  /** 受 (0008,0005) 影响的文本 VR。 */
  static final Set<VR> TEXT_VRS = Set.of(VR.SH, VR.LO, VR.ST, VR.LT, VR.UT, VR.UC, VR.PN);
  private static final int RAW_HEX_LIMIT = 64;

  private CharsetDiagnoser() {}

  /** 读取文件（不含像素数据）并诊断。文件不存在报 {@code FILE_NOT_FOUND}，不是 DICOM 报 {@code NOT_DICOM}。 */
  public static CharsetReport diagnose(Path file) {
    if (!Files.isRegularFile(file)) {
      throw new KnifeException(ErrorCode.FILE_NOT_FOUND, file.toString());
    }
    DicomFileInfo info = DicomFiles.probe(file);
    if (!info.dicom()) {
      throw new KnifeException(ErrorCode.NOT_DICOM, file + "：" + info.notDicomReason());
    }
    try (DicomInputStream dis = DicomInputStream.createWithLimitFromFileLength(file.toFile())) {
      dis.readFileMetaInformation();
      return diagnose(dis.readDatasetUntilPixelData());
    } catch (IOException | RuntimeException e) {
      throw new KnifeException(ErrorCode.NOT_DICOM, file + "：" + e.getMessage(), e);
    }
  }

  public static CharsetReport diagnose(Attributes attrs) {
    String[] declaredRaw = attrs.getStrings(Tag.SpecificCharacterSet);
    List<String> declared = declaredRaw == null ? List.of()
        : Arrays.stream(declaredRaw).map(s -> s == null ? "" : s).toList();

    List<byte[]> raws = new ArrayList<>();
    List<Field> fields = new ArrayList<>();
    collect(attrs, "", "", raws, fields);

    if (fields.isEmpty()) {
      return new CharsetReport(declared, Verdict.NO_NON_ASCII, null, List.of(),
          "所有文本字段都是 ASCII，不涉及字符集问题");
    }
    String suggested = firstValidForAll(raws);
    boolean undeclared = declared.stream().allMatch(String::isBlank);
    String declaredText = String.join("\\", declared);
    if (undeclared) {
      return new CharsetReport(declared, Verdict.UNDECLARED_NON_ASCII, suggested, fields,
          "文件没有声明字符集 (0008,0005)，但有 " + fields.size() + " 个字段含非 ASCII 字节；"
              + suggestionText(suggested));
    }
    long badFields = raws.stream().filter(r -> !declaredValid(declaredRaw, r)).count();
    if (badFields > 0) {
      return new CharsetReport(declared, Verdict.MISMATCH_SUSPECTED, suggested, fields,
          "声明的字符集为 " + declaredText + "，但有 " + badFields + " 个字段的字节不符合该编码；"
              + suggestionText(suggested));
    }
    if (declared.size() == 1 && CharsetCandidates.LATIN1.equals(declared.getFirst())
        && looksLikeGb18030(raws)) {
      String better = looksLikeMultibyteUtf8(raws) ? CharsetCandidates.UTF8 : CharsetCandidates.GB18030;
      return new CharsetReport(declared, Verdict.MISMATCH_SUSPECTED, better, fields,
          "声明的字符集为 ISO_IR 100（Latin-1），但字段内容按 " + better
              + " 解码后是中文，疑似声明错误；" + suggestionText(better));
    }
    return new CharsetReport(declared, Verdict.OK, null, fields,
        "声明的字符集 " + declaredText + " 与 " + fields.size() + " 个含非 ASCII 字节的字段一致");
  }

  private static String suggestionText(String suggested) {
    return suggested == null
        ? "没有任何候选编码能完整解码这些字段，请查看各编码的解码结果人工判断"
        : "内容更像 " + suggested + " 编码，可用 charset fix --from " + suggested + " 修复";
  }

  private static void collect(Attributes attrs, String tagPrefix, String keywordPrefix,
      List<byte[]> raws, List<Field> fields) {
    for (int tag : attrs.tags()) {
      VR vr = attrs.getVR(tag);
      String tagText = String.format("(%04X,%04X)", tag >>> 16, tag & 0xFFFF);
      String keyword = keyword(tag, tagText);
      if (vr == VR.SQ) {
        Sequence sq = attrs.getSequence(tag);
        if (sq == null) {
          continue;
        }
        for (int i = 0; i < sq.size(); i++) {
          collect(sq.get(i), tagPrefix + tagText + "[" + i + "].",
              keywordPrefix + keyword + "[" + i + "].", raws, fields);
        }
        continue;
      }
      if (!TEXT_VRS.contains(vr)) {
        continue;
      }
      byte[] raw = rawBytes(attrs, tag);
      if (raw == null || !hasNonAscii(raw)) {
        continue;
      }
      raws.add(raw);
      Map<String, String> decodings = new LinkedHashMap<>();
      List<String> validIn = new ArrayList<>();
      for (String code : CharsetCandidates.ORDER) {
        decodings.put(code, CharsetCandidates.decode(code, raw));
        if (CharsetCandidates.strictlyValid(code, raw)) {
          validIn.add(code);
        }
      }
      fields.add(new Field(tagPrefix + tagText, keywordPrefix + keyword, vr.name(), hex(raw),
          decodings, validIn));
    }
  }

  /** 从文件读入的值是原始字节；程序中设置的字符串值按数据集声明的编码转成字节。 */
  private static byte[] rawBytes(Attributes attrs, int tag) {
    Object value = attrs.getValue(tag);
    if (value instanceof byte[] b) {
      return b;
    }
    try {
      return attrs.getBytes(tag);
    } catch (Exception e) {
      return null;
    }
  }

  private static String keyword(int tag, String tagText) {
    if (((tag >>> 16) & 1) == 0) {
      String k = ElementDictionary.keywordOf(tag, null);
      if (k != null && !k.isEmpty()) {
        return k;
      }
    }
    return tagText;
  }

  private static boolean hasNonAscii(byte[] raw) {
    for (byte b : raw) {
      if ((b & 0x80) != 0 || b == 0x1B) {
        return true;
      }
    }
    return false;
  }

  private static String firstValidForAll(List<byte[]> raws) {
    for (String code : CharsetCandidates.ORDER) {
      if (raws.stream().allMatch(r -> CharsetCandidates.strictlyValid(code, r))) {
        return code;
      }
    }
    return null;
  }

  /** 按声明的编码严格判断。候选之外的声明（如 ISO_IR 6）用 dcm4che 解码，出现替换字符即视为无效。 */
  private static boolean declaredValid(String[] declared, byte[] raw) {
    String candidate = candidateOf(declared);
    if (candidate != null) {
      return CharsetCandidates.strictlyValid(candidate, raw);
    }
    String decoded = SpecificCharacterSet.valueOf(declared).decode(raw, "\\");
    return !decoded.contains("\uFFFD") && (!isAsciiDeclared(declared) || !hasNonAscii(raw));
  }

  private static String candidateOf(String[] declared) {
    for (String d : declared) {
      if (CharsetCandidates.IR58.equals(d)) {
        return CharsetCandidates.IR58;
      }
    }
    List<String> nonBlank = Arrays.stream(declared).filter(d -> d != null && !d.isBlank()).toList();
    if (nonBlank.size() == 1 && CharsetCandidates.ORDER.contains(nonBlank.getFirst())) {
      return nonBlank.getFirst();
    }
    return null;
  }

  private static boolean isAsciiDeclared(String[] declared) {
    return Arrays.stream(declared).allMatch(d -> d == null || d.isBlank() || "ISO_IR 6".equals(d));
  }

  private static boolean looksLikeGb18030(List<byte[]> raws) {
    return raws.stream().allMatch(r -> CharsetCandidates.strictlyValid(CharsetCandidates.GB18030, r))
        && raws.stream().anyMatch(r -> containsCjk(CharsetCandidates.decode(CharsetCandidates.GB18030, r)));
  }

  private static boolean looksLikeMultibyteUtf8(List<byte[]> raws) {
    return raws.stream().allMatch(r -> CharsetCandidates.strictlyValid(CharsetCandidates.UTF8, r))
        && raws.stream().anyMatch(r -> {
          String s = CharsetCandidates.decode(CharsetCandidates.UTF8, r);
          return s.codePoints().anyMatch(cp -> cp > 0x7F);
        });
  }

  private static boolean containsCjk(String s) {
    return s.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF);
  }

  private static String hex(byte[] raw) {
    int n = Math.min(raw.length, RAW_HEX_LIMIT);
    return HexFormat.ofDelimiter(" ").withUpperCase().formatHex(raw, 0, n);
  }
}
