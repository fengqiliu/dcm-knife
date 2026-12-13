package io.dcmknife.core.stgcmt;

import java.time.Duration;

/**
 * Storage SCP 的存储承诺选项。
 *
 * @param enabled 是否提供 Storage Commitment Push Model（SCP 角色）；关闭时拒绝该表示上下文
 * @param reply 回报方式
 * @param replyTo 新开关联回报的目标：节点名或 {@code AE@主机:端口}，null 表示按 Calling AE 查节点表
 * @param replyPort 节点表中也找不到时，回报到请求方 IP 的这个端口，null 表示不用
 * @param faults 故障模拟
 * @param delay 结果就绪前等待的时间
 */
public record CommitOptions(boolean enabled, ReplyMode reply, String replyTo, Integer replyPort,
    CommitFaults faults, Duration delay) {

  /** 回报方式：auto 原关联仍在就用原关联，否则新开关联；same 只用原关联；new 总是新开关联。 */
  public enum ReplyMode { AUTO, SAME, NEW }

  /** {@code delay} 的上限：停止时要等 delay 加 15 秒，过大会让停止等太久。 */
  public static final int MAX_DELAY_SECONDS = 300;

  public static final CommitOptions DEFAULT =
      new CommitOptions(true, ReplyMode.AUTO, null, null, CommitFaults.NONE, Duration.ZERO);

  public CommitOptions {
    reply = reply == null ? ReplyMode.AUTO : reply;
    faults = faults == null ? CommitFaults.NONE : faults;
    delay = delay == null || delay.isNegative() ? Duration.ZERO : delay;
  }
}
