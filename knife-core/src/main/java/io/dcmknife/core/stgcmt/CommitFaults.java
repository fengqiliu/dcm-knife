package io.dcmknife.core.stgcmt;

import java.util.Set;

/**
 * 存储承诺的故障模拟。
 *
 * @param failUids 一律回失败的实例
 * @param failEvery 每个请求中第 N、2N… 个实例回失败，null 表示不用
 * @param failReason 故障模拟的失败原因码
 */
public record CommitFaults(Set<String> failUids, Integer failEvery, int failReason) {
  public static final int DEFAULT_REASON = 0x0110;
  public static final CommitFaults NONE = new CommitFaults(Set.of(), null, DEFAULT_REASON);

  public CommitFaults {
    failUids = failUids == null ? Set.of() : Set.copyOf(failUids);
    if (failEvery != null && failEvery < 1) {
      throw new IllegalArgumentException("failEvery 必须大于 0");
    }
  }

  /** 请求中第 {@code position} 个（从 1 开始）实例是否按故障模拟回失败。 */
  boolean hits(String iuid, int position) {
    return failUids.contains(iuid) || failEvery != null && position % failEvery == 0;
  }
}
