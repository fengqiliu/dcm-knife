package io.dcmknife.core.result;

/**
 * 稳定的英文错误码及其退出码。后续任务只追加值，已有值不允许改名。
 *
 * <p>退出码：1 DICOM 层失败；2 参数或环境错误；3 需要确认但未提供。
 */
public enum ErrorCode {
  INVALID_ARGUMENT(2, "参数错误", "运行 dcmknife <命令> --help 查看用法"),
  FILE_NOT_FOUND(2, "文件或目录不存在", "检查路径是否正确，含空格的路径要加引号"),
  NODE_NOT_FOUND(2, "节点不存在", "运行 dcmknife node list 查看已保存的节点"),
  NODE_EXISTS(2, "节点已存在", "使用其他节点名，或加 --force 覆盖节点配置"),
  IO_ERROR(2, "读写文件失败", "检查磁盘空间和目录权限"),
  INTERNAL_ERROR(2, "内部错误", "加 --verbose 重新运行，并把日志反馈给开发者"),
  NOT_DICOM(1, "不是 DICOM 文件", "确认文件来源，或检查文件是否完整"),
  PARTIAL_FAILURE(1, "部分文件处理失败", "查看每个文件的错误信息，处理后重新运行"),
  SKIPPED_DICOMDIR(1, "DICOMDIR 是目录索引文件，已跳过", "DICOMDIR 不是影像，不需要处理"),
  CONFIRMATION_REQUIRED(3, "该操作需要确认", "按提示加上确认参数后重新运行"),
  PRODUCTION_CONFIRMATION_MISMATCH(
      3, "目标是生产节点，确认参数与节点名不一致", "加上 --confirm-production <节点名>，节点名必须与目标一致"),
  TOO_MANY_FILES_FOR_JSON(2, "文件太多，不适合一次输出为 JSON", "改用 --format jsonl 逐行输出");

  private final int exitCode;
  private final String message;
  private final String hint;

  ErrorCode(int exitCode, String message, String hint) {
    this.exitCode = exitCode;
    this.message = message;
    this.hint = hint;
  }

  public int exitCode() {
    return exitCode;
  }

  public String message() {
    return message;
  }

  public String hint() {
    return hint;
  }

  /** 生成错误，{@code detail} 不为空时拼在 message 后面。 */
  public KnifeError toError(String detail) {
    return new KnifeError(name(), Messages.join(message, detail), hint);
  }
}
