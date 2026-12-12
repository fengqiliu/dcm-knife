package io.dcmknife.core.edit;

import io.dcmknife.core.charset.CharsetCandidates;
import io.dcmknife.core.charset.CharsetDiagnoser;
import io.dcmknife.core.charset.CharsetReport.Verdict;
import io.dcmknife.core.dicom.BatchRewriter;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.event.EventSink;
import io.dcmknife.core.event.StopSignal;
import io.dcmknife.core.result.BatchSummary;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.SpecificCharacterSet;
import org.dcm4che3.data.Tag;

/**
 * 批量修改 tag。含非 ASCII 字符的值要能用文件声明的字符集表示：文件未声明字符集且原内容全是 ASCII 时自动声明为
 * ISO_IR 192；否则不能表示的值会让该文件失败，避免写出问号。
 */
public class EditService {
  private static final String DELIMITERS = "\\^=";

  public BatchSummary run(EditRequest req, EventSink events) {
    return run(req, events, StopSignal.NEVER);
  }

  public BatchSummary run(EditRequest req, EventSink events, StopSignal stop) {
    if (req.sets().isEmpty() && req.deletes().isEmpty()) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "请至少指定一个 --set 或 --del");
    }
    var target = new BatchRewriter.Target(req.inputs(), req.outputDir(), req.inPlace());
    return BatchRewriter.run(target, ds -> apply(ds, req), (dir, rel, result) -> dir.resolve(rel), events, stop);
  }

  static Attributes apply(Attributes ds, EditRequest req) {
    for (TagPath path : req.deletes()) {
      path.remove(ds);
    }
    boolean nonAscii = req.sets().values().stream().anyMatch(v -> !isAscii(v));
    if (nonAscii) {
      ensureCharsetFor(ds, req.sets());
    }
    for (Map.Entry<TagPath, String> e : req.sets().entrySet()) {
      e.getKey().set(ds, e.getValue());
    }
    return ds;
  }

  private static void ensureCharsetFor(Attributes ds, Map<TagPath, String> sets) {
    if (!ds.containsValue(Tag.SpecificCharacterSet)) {
      if (CharsetDiagnoser.diagnose(ds).verdict() != Verdict.NO_NON_ASCII) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
            "文件没有声明字符集，但已有非 ASCII 内容，无法确定新值的编码；请先用 charset check 确认、charset fix 修复");
      }
      ds.setSpecificCharacterSet(CharsetCandidates.UTF8);
      return;
    }
    SpecificCharacterSet cs = ds.getSpecificCharacterSet();
    for (String value : sets.values()) {
      if (!isAscii(value) && !cs.decode(cs.encode(value, DELIMITERS), DELIMITERS).equals(value)) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT,
            "值 '" + value + "' 无法用文件声明的字符集 "
                + String.join("\\", ds.getStrings(Tag.SpecificCharacterSet))
                + " 表示；请先用 charset fix 把文件转成 utf8 再修改");
      }
    }
  }

  private static boolean isAscii(String s) {
    return s.chars().allMatch(c -> c < 0x80);
  }
}
