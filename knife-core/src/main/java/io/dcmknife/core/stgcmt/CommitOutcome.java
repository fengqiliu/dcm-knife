package io.dcmknife.core.stgcmt;

import java.util.List;

/** 一次承诺请求的判定结果。 */
public record CommitOutcome(List<CommitItem> succeeded, List<CommitFailure> failed) {
  public CommitOutcome {
    succeeded = List.copyOf(succeeded);
    failed = List.copyOf(failed);
  }
}
