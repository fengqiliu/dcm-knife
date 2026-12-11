package io.dcmknife.core.diag;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.AppenderBase;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import org.slf4j.LoggerFactory;

/**
 * 收集 dcm4che（{@code org.dcm4che3.net}）在 DEBUG 级别输出的 PDU 日志，只保留以指定关联名开头的行。
 *
 * <p>收集期间该 logger 临时调到 DEBUG 且不向上传递，原本就会输出的日志（不低于原有效级别）由路由 appender 转交给
 * 根 logger 的 appender，因此控制台和日志文件不会多出 DEBUG 行。多个收集可以同时进行，最后一个结束时恢复原设置。
 */
public final class PduLogCapture {
  static final String LOGGER = "org.dcm4che3.net";
  private static final int MAX_LINES = 2000;
  private static final Object LOCK = new Object();
  private static final Set<PduLogCapture> ACTIVE = new CopyOnWriteArraySet<>();
  private static Router router;
  private static Level savedLevel;
  private static boolean savedAdditive;

  private final String prefix;
  private final List<String> lines = Collections.synchronizedList(new ArrayList<>());
  private volatile boolean stopped;

  private PduLogCapture(String prefix) {
    this.prefix = prefix;
  }

  /** 开始收集以 {@code associationName} 开头的日志行（可以只给前缀，如 {@code CALLING->CALLED(}）。 */
  public static PduLogCapture start(String associationName) {
    var capture = new PduLogCapture(associationName);
    if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext context)) {
      capture.stopped = true;
      return capture;
    }
    synchronized (LOCK) {
      if (ACTIVE.isEmpty()) {
        Logger logger = context.getLogger(LOGGER);
        savedLevel = logger.getLevel();
        savedAdditive = logger.isAdditive();
        Level threshold = logger.getEffectiveLevel();
        router = new Router(context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME), threshold);
        router.setContext(context);
        router.start();
        logger.addAppender(router);
        logger.setAdditive(false);
        logger.setLevel(Level.DEBUG);
      }
      ACTIVE.add(capture);
    }
    return capture;
  }

  /** 结束收集并返回日志行；重复调用返回同样的结果。 */
  public List<String> stop() {
    synchronized (LOCK) {
      if (!stopped) {
        stopped = true;
        ACTIVE.remove(this);
        if (ACTIVE.isEmpty() && router != null
            && LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
          Logger logger = context.getLogger(LOGGER);
          logger.detachAppender(router);
          logger.setLevel(savedLevel);
          logger.setAdditive(savedAdditive);
          router.stop();
          router = null;
        }
      }
    }
    synchronized (lines) {
      return List.copyOf(lines);
    }
  }

  private void offer(String message, String formatted) {
    if (!stopped && message.startsWith(prefix) && lines.size() < MAX_LINES) {
      lines.add(formatted);
    }
  }

  /** 把事件分发给各个收集，并把原本就该输出的事件转交给根 logger 的 appender。 */
  private static final class Router extends AppenderBase<ILoggingEvent> {
    private final Logger root;
    private final Level threshold;

    Router(Logger root, Level threshold) {
      this.root = root;
      this.threshold = threshold;
    }

    @Override
    protected void append(ILoggingEvent e) {
      String message = e.getFormattedMessage();
      if (message != null) {
        String formatted = e.getLevel() + " " + message;
        for (PduLogCapture c : ACTIVE) {
          c.offer(message, formatted);
        }
      }
      if (e.getLevel().isGreaterOrEqual(threshold)) {
        for (Iterator<Appender<ILoggingEvent>> it = root.iteratorForAppenders(); it.hasNext(); ) {
          it.next().doAppend(e);
        }
      }
    }
  }
}
