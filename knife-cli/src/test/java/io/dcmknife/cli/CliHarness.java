package io.dcmknife.cli;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 在进程内运行 dcmknife 命令并捕获 stdout/stderr。每个会话都会注入 {@code --home}（除非参数里已经给了）。
 *
 * <p>用法：{@code CliHarness.run(...)}（使用新的临时 home），或 {@code CliHarness.withTempHome()} /
 * {@code CliHarness.withHome(path)} 得到一个会话，在同一个 home 下多次 {@code run(...)}。
 */
public final class CliHarness {

  static final ObjectMapper MAPPER =
      new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  static final Duration EVENT_TIMEOUT = Duration.ofSeconds(15);

  private CliHarness() {}

  /** 使用新的临时 home 运行一次命令。 */
  public static CliRun run(String... args) {
    return withTempHome().run(args);
  }

  /** 模拟系统默认编码为 {@code charsetName} 的控制台：text 模式的 stdout 按该编码写出。 */
  public static CliRun runWithDefaultCharset(String charsetName, String... args) {
    return withTempHome().runWithCharset(Charset.forName(charsetName), args);
  }

  public static Session withTempHome() {
    try {
      return new Session(Files.createTempDirectory("dcmknife-home"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static Session withHome(Path home) {
    return new Session(home);
  }

  /** 绑定到某个 home 目录的会话。 */
  public static final class Session {
    private final Path home;

    Session(Path home) {
      this.home = home;
    }

    public Path home() {
      return home;
    }

    public CliRun run(String... args) {
      return runWithCharset(StandardCharsets.UTF_8, args);
    }

    CliRun runWithCharset(Charset consoleCharset, String... args) {
      var outBytes = new ByteArrayOutputStream();
      var errBytes = new ByteArrayOutputStream();
      int code;
      try (var out = new PrintStream(outBytes, true, consoleCharset);
          var err = new PrintStream(errBytes, true, StandardCharsets.UTF_8)) {
        code = Main.run(withHomeArg(args), out, err);
      }
      return CliRun.of(code, outBytes.toByteArray(), errBytes.toByteArray());
    }

    /** 在后台线程运行命令（供 SCP 类长时间运行的命令使用）。 */
    public AsyncRun runAsync(String... args) {
      var outBytes = new ByteArrayOutputStream();
      var errBytes = new ByteArrayOutputStream();
      var out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
      var err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);
      String[] full = withHomeArg(args);
      CompletableFuture<Integer> future =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return Main.run(full, out, err);
                } finally {
                  out.flush();
                  err.flush();
                }
              },
              r -> {
                Thread t = new Thread(r, "cli-harness-async");
                t.setDaemon(true);
                t.start();
              });
      return new AsyncRun(future, outBytes, errBytes);
    }

    private String[] withHomeArg(String[] args) {
      boolean hasHome =
          Arrays.stream(args).anyMatch(a -> a.equals("--home") || a.startsWith("--home="));
      if (hasHome) {
        return args;
      }
      String[] full = Arrays.copyOf(args, args.length + 2);
      full[args.length] = "--home";
      full[args.length + 1] = home.toString();
      return full;
    }
  }

  /** 一次运行的结果。stdout 按 UTF-8 解码。 */
  public record CliRun(int exitCode, String stdout, byte[] stdoutBytes, String stderr) {

    static CliRun of(int code, byte[] out, byte[] err) {
      return new CliRun(
          code,
          new String(out, StandardCharsets.UTF_8),
          out,
          new String(err, StandardCharsets.UTF_8));
    }

    public JsonNode stdoutJson() {
      try {
        return MAPPER.readTree(stdout);
      } catch (IOException e) {
        throw new AssertionError("stdout 不是合法 JSON：\n" + stdout + "\nstderr:\n" + stderr, e);
      }
    }

    public List<JsonNode> stdoutJsonLines() {
      return parseLines(stdout);
    }

    public JsonNode lastJsonLine() {
      List<JsonNode> lines = stdoutJsonLines();
      if (lines.isEmpty()) {
        throw new AssertionError("stdout 没有 JSON 行。stderr:\n" + stderr);
      }
      return lines.get(lines.size() - 1);
    }
  }

  /** 后台运行中的命令。 */
  public static final class AsyncRun {
    private final CompletableFuture<Integer> future;
    private final ByteArrayOutputStream outBytes;
    private final ByteArrayOutputStream errBytes;

    AsyncRun(
        CompletableFuture<Integer> future,
        ByteArrayOutputStream outBytes,
        ByteArrayOutputStream errBytes) {
      this.future = future;
      this.outBytes = outBytes;
      this.errBytes = errBytes;
    }

    /** 读取 jsonl 输出，直到出现指定事件，返回该事件行；超时 15 秒。 */
    public JsonNode awaitEvent(String event) {
      long deadline = System.nanoTime() + EVENT_TIMEOUT.toNanos();
      while (System.nanoTime() < deadline) {
        for (JsonNode line : parseCompleteLines(outBytes.toString(StandardCharsets.UTF_8))) {
          if (event.equals(line.path("event").asText())) {
            return line;
          }
        }
        if (future.isDone()) {
          break;
        }
        try {
          Thread.sleep(20);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError("等待事件时被中断", e);
        }
      }
      for (JsonNode line : parseCompleteLines(outBytes.toString(StandardCharsets.UTF_8))) {
        if (event.equals(line.path("event").asText())) {
          return line;
        }
      }
      throw new AssertionError(
          "未等到事件 " + event + "。stdout:\n" + outBytes.toString(StandardCharsets.UTF_8)
              + "\nstderr:\n" + errBytes.toString(StandardCharsets.UTF_8));
    }

    public CliRun await(Duration timeout) {
      try {
        int code = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        return CliRun.of(code, outBytes.toByteArray(), errBytes.toByteArray());
      } catch (TimeoutException e) {
        throw new AssertionError(
            "命令在 " + timeout + " 内没有结束。stderr:\n" + errBytes.toString(StandardCharsets.UTF_8),
            e);
      } catch (ExecutionException e) {
        throw new AssertionError("命令抛出异常", e.getCause());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("等待命令结束时被中断", e);
      }
    }
  }

  static List<JsonNode> parseLines(String text) {
    List<JsonNode> result = new ArrayList<>();
    for (String line : text.split("\\R")) {
      if (line.isBlank()) {
        continue;
      }
      try {
        result.add(MAPPER.readTree(line));
      } catch (IOException e) {
        throw new AssertionError("stdout 中有非 JSON 行：" + line, e);
      }
    }
    return result;
  }

  /** 只解析以换行结尾的完整行，避免读到写了一半的行。 */
  private static List<JsonNode> parseCompleteLines(String text) {
    int lastNewline = Math.max(text.lastIndexOf('\n'), text.lastIndexOf('\r'));
    return lastNewline < 0 ? List.of() : parseLines(text.substring(0, lastNewline + 1));
  }
}
