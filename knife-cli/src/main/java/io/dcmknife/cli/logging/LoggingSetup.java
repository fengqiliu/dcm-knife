package io.dcmknife.cli.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.rolling.FixedWindowRollingPolicy;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy;
import ch.qos.logback.core.util.FileSize;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LoggingSetup {
  private static final String PATTERN = "%d{yyyy-MM-dd HH:mm:ss.SSS} %-5level %logger - %msg%n";

  private LoggingSetup() {}

  /** 返回关闭本次文件日志的操作，供命令结束时释放文件句柄。 */
  public static synchronized Runnable configure(Path logsDirOrNull, boolean verbose) {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    context.reset();

    var root = context.getLogger(Logger.ROOT_LOGGER_NAME);
    root.setLevel(Level.WARN);
    if (verbose) {
      context.getLogger("io.dcmknife").setLevel(Level.DEBUG);
      context.getLogger("org.dcm4che3.net").setLevel(Level.INFO);
    }

    var stderr = new ConsoleAppender<ILoggingEvent>();
    stderr.setContext(context);
    stderr.setName("STDERR");
    stderr.setTarget("System.err");
    stderr.setEncoder(encoder(context, System.err.charset()));
    stderr.start();
    root.addAppender(stderr);

    if (logsDirOrNull != null) {
      var file = rollingFile(context, logsDirOrNull.resolve("dcmknife.log"));
      if (file.isStarted()) {
        root.addAppender(file);
        return () -> {
          root.detachAppender(file);
          file.stop();
        };
      } else {
        root.warn("无法写入日志文件：{}", file.getFile());
      }
    }
    return () -> {};
  }

  private static PatternLayoutEncoder encoder(LoggerContext context, Charset charset) {
    var encoder = new PatternLayoutEncoder();
    encoder.setContext(context);
    encoder.setCharset(charset);
    encoder.setPattern(PATTERN);
    encoder.start();
    return encoder;
  }

  private static RollingFileAppender<ILoggingEvent> rollingFile(LoggerContext context, Path path) {
    var appender = new RollingFileAppender<ILoggingEvent>();
    appender.setContext(context);
    appender.setName("FILE");
    appender.setFile(path.toString());
    appender.setEncoder(encoder(context, StandardCharsets.UTF_8));

    var rolling = new FixedWindowRollingPolicy();
    rolling.setContext(context);
    rolling.setParent(appender);
    rolling.setFileNamePattern(path + ".%i");
    rolling.setMinIndex(1);
    rolling.setMaxIndex(5);
    rolling.start();
    appender.setRollingPolicy(rolling);

    var trigger = new SizeBasedTriggeringPolicy<ILoggingEvent>();
    trigger.setContext(context);
    trigger.setMaxFileSize(FileSize.valueOf("10MB"));
    trigger.start();
    appender.setTriggeringPolicy(trigger);
    appender.start();
    return appender;
  }
}
