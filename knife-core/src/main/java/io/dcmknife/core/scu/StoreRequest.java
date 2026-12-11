package io.dcmknife.core.scu;

import io.dcmknife.core.config.Node;
import java.nio.file.Path;
import java.util.List;

/**
 * 发送请求。续传（{@code resumeJobId} 不为空）时 inputs 取自任务记录，node 为 null 时也沿用任务记录。
 *
 * @param parallel 并发关联数，至少为 1
 */
public record StoreRequest(Node node, List<Path> inputs, int parallel, String resumeJobId, String confirmProduction) {
  public StoreRequest {
    inputs = inputs == null ? List.of() : List.copyOf(inputs);
    parallel = Math.max(parallel, 1);
  }
}
