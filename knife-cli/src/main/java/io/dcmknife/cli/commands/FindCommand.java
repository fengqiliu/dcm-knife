package io.dcmknife.cli.commands;

import io.dcmknife.cli.CommandContext;
import io.dcmknife.cli.GlobalOptions;
import io.dcmknife.cli.KnifeCommand;
import io.dcmknife.cli.Runner;
import io.dcmknife.cli.text.FindTextView;
import io.dcmknife.core.diag.StatusInfo;
import io.dcmknife.core.dicom.TagPath;
import io.dcmknife.core.net.ScuConnector;
import io.dcmknife.core.result.CommandResult;
import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import io.dcmknife.core.scu.FindRequest;
import io.dcmknife.core.scu.FindService;
import io.dcmknife.core.scu.Level;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "find", mixinStandardHelpOptions = true, description = "C-FIND 查询（患者/检查/序列/图像层级，或工作列表）",
    footer = {"", "示例：",
        "  dcmknife find pacs --level STUDY -k PatientID=P001 -k StudyDate=20261201-20261231",
        "  dcmknife find ris --level MWL -k Modality=CT -k \"PatientName=张*\"",
        "", "MWL 查询中的 Modality、ScheduledStationAETitle、ScheduledProcedureStepStartDate 等键会自动放进 SPS 序列。"})
public final class FindCommand implements Callable<Integer> {
  static final String NAME = "find";

  @ParentCommand KnifeCommand parent;
  @Mixin GlobalOptions global;
  @Mixin NetworkOptions network;

  @Parameters(index = "0", paramLabel = "<节点>", description = "节点名，或 AE@主机:端口")
  String target;

  @Option(names = "--level", required = true, paramLabel = "<层级>",
      description = "PATIENT、STUDY、SERIES、IMAGE 或 MWL")
  Level level;

  @Option(names = {"-k", "--key"}, paramLabel = "<TAG=值>", description = "匹配键，可重复；支持 * ? 通配符和日期区间")
  List<String> keys = new ArrayList<>();

  @Option(names = {"-r", "--return"}, paramLabel = "<TAG>", description = "额外返回的键，可重复")
  List<String> returnKeys = new ArrayList<>();

  @Option(names = "--model", paramLabel = "<模型>", description = "study-root 或 patient-root（默认按层级选择）")
  String model;

  @Option(names = "--max-results", paramLabel = "<N>", defaultValue = "1000", description = "最多接收的结果数（默认 1000）")
  int maxResults;

  /** find 的结果（诊断报告放在外层 diagnosis）。 */
  public record FindView(String level, String sopClassUid, int count, boolean truncated,
      List<Map<String, Object>> matches, StatusInfo finalStatus) {}

  @Override
  public Integer call() {
    var ctx = new CommandContext(global, parent.out(), parent.err());
    return Runner.execute(ctx, NAME, this::run, FindTextView::render);
  }

  private CommandResult run(CommandContext ctx) {
    if (maxResults < 1 || maxResults > 100_000) {
      throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "--max-results 必须在 1 到 100000 之间");
    }
    Map<TagPath, String> parsed = new LinkedHashMap<>();
    for (String k : keys) {
      int eq = k.indexOf('=');
      if (eq <= 0) {
        throw new KnifeException(ErrorCode.INVALID_ARGUMENT, "-k 需要写成 TAG=值，当前为 '" + k + "'");
      }
      parsed.put(TagPath.parse(k.substring(0, eq)), k.substring(eq + 1));
    }
    List<TagPath> returns = returnKeys.stream().map(TagPath::parse).toList();
    var node = network.resolve(ctx, target);
    try (ScuConnector connector = network.connector(ctx)) {
      var r = new FindService().find(connector,
          new FindRequest(node, level, parsed, returns, model, maxResults));
      var view = new FindView(r.level(), r.sopClassUid(), r.count(), r.truncated(), r.matches(), r.finalStatus());
      CommandResult result = r.error() == null ? CommandResult.success(NAME, view)
          : CommandResult.failure(NAME, r.error(), view);
      return result.withDiagnosis(r.report());
    }
  }
}
