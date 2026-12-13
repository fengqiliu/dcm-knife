package io.dcmknife.core.scp;

import io.dcmknife.core.stgcmt.CommitOptions;
import java.nio.file.Path;
import java.util.Set;

/**
 * Storage SCP 选项。
 *
 * @param bindHost 监听地址，null 时为 0.0.0.0
 * @param acceptCallingAets 允许的对方 AE，空集表示接受任意
 * @param sopClasses 接受的 SOP 类，空集表示全部
 * @param transferSyntaxes 接受的传输语法，空集表示全部
 * @param respondStatus 固定返回的状态码（模拟对方出错），null 表示正常处理
 * @param commit 存储承诺选项，null 视为 {@link CommitOptions#DEFAULT}
 */
public record StorageScpOptions(
    String aet, String bindHost, int port, Path dir, Set<String> acceptCallingAets,
    Set<String> sopClasses, Set<String> transferSyntaxes, Integer respondStatus, CommitOptions commit) {

  public StorageScpOptions(String aet, String bindHost, int port, Path dir, Set<String> acceptCallingAets,
      Set<String> sopClasses, Set<String> transferSyntaxes, Integer respondStatus) {
    this(aet, bindHost, port, dir, acceptCallingAets, sopClasses, transferSyntaxes, respondStatus, null);
  }

  public StorageScpOptions {
    bindHost = bindHost == null ? "0.0.0.0" : bindHost;
    acceptCallingAets = acceptCallingAets == null ? Set.of() : Set.copyOf(acceptCallingAets);
    sopClasses = sopClasses == null ? Set.of() : Set.copyOf(sopClasses);
    transferSyntaxes = transferSyntaxes == null ? Set.of() : Set.copyOf(transferSyntaxes);
    commit = commit == null ? CommitOptions.DEFAULT : commit;
  }
}
