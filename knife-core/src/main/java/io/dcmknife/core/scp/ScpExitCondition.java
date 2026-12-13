package io.dcmknife.core.scp;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/** 服务端的自动退出条件；各项为 null 表示不限。 */
public final class ScpExitCondition {
  public static final String MAX_FILES = "MAX_FILES";
  public static final String MAX_ASSOCIATIONS = "MAX_ASSOCIATIONS";
  public static final String IDLE_TIMEOUT = "IDLE_TIMEOUT";
  public static final String DURATION = "DURATION";
  public static final String INTERRUPTED = "INTERRUPTED";

  private final Integer maxFiles;
  private final Integer maxAssociations;
  private final Duration idleTimeout;
  private final Duration duration;
  private final Instant started = Instant.now();
  private final AtomicInteger files = new AtomicInteger();
  private final AtomicInteger associations = new AtomicInteger();
  private volatile Instant lastActivity = started;

  public ScpExitCondition(Integer maxFiles, Integer maxAssociations, Duration idleTimeout, Duration duration) {
    this.maxFiles = maxFiles;
    this.maxAssociations = maxAssociations;
    this.idleTimeout = idleTimeout;
    this.duration = duration;
  }

  public void onFileStored() {
    files.incrementAndGet();
    lastActivity = Instant.now();
  }

  public void onAssociationClosed() {
    associations.incrementAndGet();
    lastActivity = Instant.now();
  }

  /** 存储承诺、MPPS 等活动：只刷新空闲计时，不计入文件数和关联数。 */
  public void onActivity() {
    lastActivity = Instant.now();
  }

  /** 已满足的退出原因。 */
  public Optional<String> reached(Instant now) {
    if (maxFiles != null && files.get() >= maxFiles) {
      return Optional.of(MAX_FILES);
    }
    if (maxAssociations != null && associations.get() >= maxAssociations) {
      return Optional.of(MAX_ASSOCIATIONS);
    }
    if (duration != null && !now.isBefore(started.plus(duration))) {
      return Optional.of(DURATION);
    }
    if (idleTimeout != null && !now.isBefore(lastActivity.plus(idleTimeout))) {
      return Optional.of(IDLE_TIMEOUT);
    }
    return Optional.empty();
  }
}
