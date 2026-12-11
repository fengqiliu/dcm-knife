package io.dcmknife.cli;

import io.dcmknife.cli.output.Format;
import java.nio.file.Path;
import picocli.CommandLine.Option;
import picocli.CommandLine.ScopeType;

/** 所有子命令共用的选项（picocli mixin）。 */
public class GlobalOptions {

  @Option(
      names = "--format",
      scope = ScopeType.INHERIT,
      paramLabel = "<text|json|jsonl>",
      description = "输出格式：text（默认）、json、jsonl",
      defaultValue = "text",
      converter = FormatConverter.class)
  Format format = Format.TEXT;

  @Option(names = "--home", scope = ScopeType.INHERIT, paramLabel = "<目录>",
      description = "便携目录（配置、数据、日志）")
  Path home;

  @Option(names = "--verbose", scope = ScopeType.INHERIT, description = "输出调试日志到 stderr")
  boolean verbose;

  @Option(names = "--no-color", scope = ScopeType.INHERIT, description = "关闭颜色")
  boolean noColor;

  public Format format() {
    return format;
  }

  public Path home() {
    return home;
  }

  public boolean verbose() {
    return verbose;
  }

  public boolean noColor() {
    return noColor;
  }

  static final class FormatConverter implements picocli.CommandLine.ITypeConverter<Format> {
    @Override
    public Format convert(String value) {
      Format f = Format.parseOrNull(value);
      if (f == null) {
        throw new picocli.CommandLine.TypeConversionException(
            "不支持的输出格式 '" + value + "'，可选：text、json、jsonl");
      }
      return f;
    }
  }
}
