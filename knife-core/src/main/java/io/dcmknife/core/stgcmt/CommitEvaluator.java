package io.dcmknife.core.stgcmt;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 按收到的影像判定存储承诺：在收图目录里、文件仍在、SOP 类一致才算成功；再叠加故障模拟。 */
public final class CommitEvaluator {
  /** 事件中失败列表的上限。 */
  public static final int MAX_FAILURES = 1000;
  public static final int NO_SUCH_OBJECT = 0x0112;
  public static final int CLASS_INSTANCE_CONFLICT = 0x0119;

  private CommitEvaluator() {}

  public static CommitOutcome evaluate(List<CommitItem> items, CommitLookup lookup, CommitFaults faults) {
    CommitFaults f = faults == null ? CommitFaults.NONE : faults;
    CommitLookup requestLookup = lookup.forRequest();
    List<CommitItem> ok = new ArrayList<>();
    List<CommitFailure> failed = new ArrayList<>();
    int position = 0;
    for (CommitItem item : items) {
      position++;
      Optional<CommitLookup.Found> found = item.sopInstanceUid() == null ? Optional.empty()
          : requestLookup.find(item.sopInstanceUid());
      if (found.isEmpty()) {
        failed.add(failure(item, NO_SUCH_OBJECT, "收图目录中没有这个实例，可能没有发送成功或发往了其他 AE"));
      } else if (!Files.isRegularFile(found.get().path())) {
        failed.add(failure(item, NO_SUCH_OBJECT, "收到过这个实例，但文件已不在收图目录中（可能被删除或移走）"));
      } else if (!java.util.Objects.equals(found.get().sopClassUid(), item.sopClassUid())) {
        failed.add(failure(item, CLASS_INSTANCE_CONFLICT,
            "SOP 类不一致：请求中为 " + item.sopClassUid() + "，收到的是 " + found.get().sopClassUid()));
      } else if (f.hits(item.sopInstanceUid(), position)) {
        failed.add(failure(item, f.failReason(), "故障模拟：按设置回承诺失败"));
      } else {
        ok.add(item);
      }
    }
    return new CommitOutcome(ok, failed);
  }

  /** 事件中使用的失败列表：最多 {@value #MAX_FAILURES} 条。 */
  public static List<CommitFailure> cappedFailures(List<CommitFailure> failures) {
    return failures.size() <= MAX_FAILURES ? failures : failures.subList(0, MAX_FAILURES);
  }

  private static CommitFailure failure(CommitItem item, int reason, String text) {
    return new CommitFailure(item.sopInstanceUid(), item.sopClassUid(), reason, text);
  }
}
