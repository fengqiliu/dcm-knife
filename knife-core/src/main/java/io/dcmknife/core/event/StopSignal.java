package io.dcmknife.core.event;

/** 协作式停止标记：长任务在处理每个文件前检查，停止后不再开始新文件。 */
public final class StopSignal {
  /** 永不停止，供不支持停止的调用方使用。 */
  public static final StopSignal NEVER = new StopSignal();

  private volatile boolean stopped;

  public void stop() {
    if (this == NEVER) {
      throw new IllegalStateException("StopSignal.NEVER 不能停止");
    }
    stopped = true;
  }

  public boolean stopped() {
    return stopped;
  }
}
