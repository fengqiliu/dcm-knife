package io.dcmknife.core.stgcmt;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;

/** 经交易和清单核对的 N-EVENT-REPORT。失败明细的上限与模拟端一致。 */
public record CommitReport(int succeeded, int failed, List<CommitFailure> failures) {
  static CommitReport parse(String tx, List<CommitItem> requested, Attributes cmd, Attributes info) {
    if (!UID.StorageCommitmentPushModel.equals(single(cmd, Tag.AffectedSOPClassUID))
        || !UID.StorageCommitmentPushModelInstance.equals(single(cmd, Tag.AffectedSOPInstanceUID))) {
      throw new IllegalArgumentException("回报的 SOP 类或实例不属于存储承诺 Push Model");
    }
    if (info == null || !tx.equals(single(info, Tag.TransactionUID))) {
      throw new IllegalArgumentException("回报的 Transaction UID 缺失或不匹配");
    }
    Set<CommitItem> remaining = new HashSet<>(requested);
    var success = info.getSequence(Tag.ReferencedSOPSequence);
    var failure = info.getSequence(Tag.FailedSOPSequence);
    int failed = failure == null ? 0 : failure.size();
    if ((failed == 0 && info.contains(Tag.FailedSOPSequence))
        || cmd.getInt(Tag.EventTypeID, 0) != (failed == 0 ? 1 : 2)) {
      throw new IllegalArgumentException("Event Type ID 与失败清单不一致");
    }
    if (success != null) {
      for (var item : success) take(remaining, item);
    }
    var details = new ArrayList<CommitFailure>();
    if (failure != null) {
      for (var item : failure) {
        var ref = take(remaining, item);
        int reason = item.getInt(Tag.FailureReason, -1);
        if (reason < 0 || reason > 0xffff) {
          throw new IllegalArgumentException("失败实例缺少有效的 Failure Reason");
        }
        if (details.size() < CommitEvaluator.MAX_FAILURES) {
          details.add(new CommitFailure(ref.sopInstanceUid(), ref.sopClassUid(), reason, explain(reason)));
        }
      }
    }
    if (!remaining.isEmpty()) {
      throw new IllegalArgumentException("回报遗漏 " + remaining.size() + " 个请求实例");
    }
    return new CommitReport(requested.size() - failed, failed, List.copyOf(details));
  }

  private static String single(Attributes a, int tag) {
    String[] values = a.getStrings(tag);
    return values != null && values.length == 1 ? values[0] : null;
  }

  private static CommitItem take(Set<CommitItem> remaining, Attributes item) {
    var ref = new CommitItem(single(item, Tag.ReferencedSOPClassUID), single(item, Tag.ReferencedSOPInstanceUID));
    if (!remaining.remove(ref)) {
      throw new IllegalArgumentException("回报中存在重复、未知或 SOP 类不匹配的实例");
    }
    return ref;
  }

  private static String explain(int reason) {
    return switch (reason) {
      case 0x0110 -> "处理失败，请查看 PACS 日志";
      case 0x0112 -> "找不到实例，请核对发送结果和目标 AE";
      case 0x0119 -> "SOP 类与实例不匹配，请核对文件头";
      case 0x0122 -> "不支持此 SOP 类，请核对 PACS 配置";
      case 0x0213 -> "资源不足，请检查 PACS 存储空间";
      case 0x0131 -> "事务 UID 重复，请核对 PACS 事务记录";
      default -> "对端返回失败，请按原因码核查 PACS 日志";
    };
  }
}
