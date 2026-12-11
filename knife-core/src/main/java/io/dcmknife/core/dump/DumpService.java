package io.dcmknife.core.dump;

import io.dcmknife.core.charset.CharsetDiagnoser;
import io.dcmknife.core.charset.CharsetReport;
import io.dcmknife.core.dicom.AttributesJson;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.BulkData;
import org.dcm4che3.data.ElementDictionary;
import org.dcm4che3.data.Fragments;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.data.Value;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomInputStream.IncludeBulkData;

/** 读取单个文件并生成 tag 树。大块二进制（像素数据等）只记录位置和长度，不读进内存。 */
public class DumpService {

  public DumpResult dump(Path file, DumpOptions opts) {
    if (!Files.isRegularFile(file)) {
      throw new KnifeException(ErrorCode.FILE_NOT_FOUND, file.toString());
    }
    Attributes fmi;
    Attributes dataset;
    String ts;
    try {
      if (Files.size(file) == 0) {
        throw new KnifeException(ErrorCode.NOT_DICOM, "空文件（0 字节）：" + file);
      }
      try (DicomInputStream dis = DicomInputStream.createWithLimitFromFileLength(file.toFile())) {
        dis.setURI(file.toUri().toString());
        dis.setIncludeBulkData(IncludeBulkData.URI);
        fmi = dis.readFileMetaInformation();
        dataset = dis.readDataset();
        ts = dis.getTransferSyntax();
      }
    } catch (KnifeException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
      throw new KnifeException(ErrorCode.NOT_DICOM, file + "：" + reason, e);
    }
    if (fmi == null && !dataset.containsValue(Tag.SOPClassUID)) {
      throw new KnifeException(ErrorCode.NOT_DICOM, file + "：没有文件元信息，也没有 SOP Class UID");
    }
    CharsetReport charset = opts.charsetCheck() ? CharsetDiagnoser.diagnose(dataset) : null;
    return new DumpResult(file.toString(), fileMeta(fmi, ts), nodes(dataset, opts), charset);
  }

  private static DumpResult.FileMeta fileMeta(Attributes fmi, String streamTs) {
    String ts = fmi == null ? streamTs : fmi.getString(Tag.TransferSyntaxUID, streamTs);
    if (fmi == null) {
      return new DumpResult.FileMeta(ts, UID.nameOf(ts), null, null, null, null);
    }
    return new DumpResult.FileMeta(
        ts,
        UID.nameOf(ts),
        fmi.getString(Tag.MediaStorageSOPClassUID),
        fmi.getString(Tag.ImplementationClassUID),
        fmi.getString(Tag.ImplementationVersionName),
        fmi.getString(Tag.SourceApplicationEntityTitle));
  }

  private static List<DumpNode> nodes(Attributes attrs, DumpOptions opts) {
    List<DumpNode> list = new ArrayList<>();
    for (int tag : attrs.tags()) {
      list.add(node(attrs, tag, opts));
    }
    return list;
  }

  private static DumpNode node(Attributes attrs, int tag, DumpOptions opts) {
    VR vr = attrs.getVR(tag);
    Object value = attrs.getValue(tag);
    boolean privateGroup = ((tag >>> 16) & 1) != 0;
    int element = tag & 0xFFFF;
    boolean creatorElement = privateGroup && element >= 0x0010 && element <= 0x00FF;
    String creator = privateGroup && element > 0x00FF ? attrs.getPrivateCreator(tag) : null;
    String keyword = creatorElement ? "PrivateCreator" : keyword(tag, creator);
    String tagText = String.format("(%04X,%04X)", tag >>> 16, element);
    String vrText = vr == null ? "UN" : vr.name();

    if (value instanceof Sequence sq) {
      List<List<DumpNode>> items = new ArrayList<>(sq.size());
      for (Attributes item : sq) {
        items.add(nodes(item, opts));
      }
      return new DumpNode(tagText, keyword, vrText, -1, List.of(), creator, items, null);
    }
    if (value instanceof BulkData bd) {
      long length = bd.longLength();
      return new DumpNode(tagText, keyword, vrText, length, List.of(), creator, null,
          bulkText(tag, length));
    }
    if (value instanceof Fragments fragments) {
      long total = 0;
      for (Object f : fragments) {
        if (f instanceof BulkData bd) {
          total += Math.max(bd.longLength(), 0);
        } else if (f instanceof byte[] b) {
          total += b.length;
        }
      }
      String kind = tag == Tag.PixelData ? "像素数据" : "二进制数据";
      return new DumpNode(tagText, keyword, vrText, -1, List.of(), creator, null,
          "<" + kind + "（封装）" + fragments.size() + " 个片段，共 " + total + " 字节>");
    }
    long length = value instanceof byte[] b ? b.length : value == Value.NULL ? 0 : -1;
    List<String> values;
    if (value == Value.NULL || value == null) {
      values = List.of();
    } else if (AttributesJson.isBinary(vr) && value instanceof byte[] bytes) {
      values = List.of(truncate(hex(bytes, opts.maxValueLength()), opts.maxValueLength()));
    } else {
      values = strings(attrs, tag, opts.maxValueLength());
    }
    return new DumpNode(tagText, keyword, vrText, length, values, creator, null, null);
  }

  private static List<String> strings(Attributes attrs, int tag, int max) {
    String[] raw;
    try {
      raw = attrs.getStrings(tag);
    } catch (RuntimeException e) {
      return List.of("<无法解码：" + e.getMessage() + ">");
    }
    if (raw == null) {
      return List.of();
    }
    List<String> out = new ArrayList<>(raw.length);
    for (String s : raw) {
      out.add(truncate(s == null ? "" : s, max));
    }
    return out;
  }

  private static String keyword(int tag, String creator) {
    String k = ElementDictionary.keywordOf(tag, creator);
    return k == null || k.isEmpty() ? null : k;
  }

  private static String bulkText(int tag, long length) {
    String kind = tag == Tag.PixelData ? "像素数据" : "二进制数据";
    return length < 0 ? "<" + kind + "，长度未定义>" : "<" + kind + " " + length + " 字节>";
  }

  private static String hex(byte[] bytes, int max) {
    int n = max <= 0 ? bytes.length : Math.min(bytes.length, max / 3 + 1);
    String s = HexFormat.ofDelimiter(" ").formatHex(bytes, 0, n);
    return n < bytes.length ? s + " …" : s;
  }

  private static String truncate(String s, int max) {
    if (max <= 0 || s.length() <= max) {
      return s;
    }
    return s.substring(0, max) + "…";
  }
}
