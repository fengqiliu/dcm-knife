package io.dcmknife.core.event;

/** 协作式停止标记：长任务在处理每个文件前检查，停止后不再开始新文件。 */
public final class StopSignal {
  /** 永不停止，供不支持停止的调用方使用。 */
  public static final StopSignal NEVER = new StopSignal();

  private volatile boolean stopped;
  private Runnable listener;

  /** 绑定当前正在执行的请求。即使停止先于绑定到达，回调也只调用一次。 */
  public Runnable onStop(Runnable callback) {
    if (this == NEVER) return () -> {};
    synchronized (this) {
      if (!stopped) {
        if (listener != null) throw new IllegalStateException("已有正在执行的请求");
        listener = callback;
        return () -> {
          synchronized (this) {
            if (listener == callback) listener = null;
          }
        };
      }
    }
    callback.run();
    return () -> {};
  }

  public void stop() {
    if (this == NEVER) {
      throw new IllegalStateException("StopSignal.NEVER 不能停止");
    }
    Runnable callback;
    synchronized (this) {
      if (stopped) return;
      stopped = true;
      callback = listener;
      listener = null;
    }
    if (callback != null) callback.run();
  }

  public boolean stopped() {
    return stopped;
  }
}
