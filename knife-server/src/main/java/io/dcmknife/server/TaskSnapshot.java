package io.dcmknife.server;

import io.dcmknife.core.result.KnifeError;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 后台任务的快照，大小与文件数无关。
 *
 * @param state RUNNING、SUCCEEDED、FAILED 或 STOPPED
 * @param total 来自 progress 事件；还没收到时为 0
 * @param recent 最近 200 条逐文件结果，新的在前
 * @param failures 最多 1,000 条失败或跳过的文件
 * @param associations 最近 50 份关联报告
 */
public record TaskSnapshot(
    String id, String kind, String title, String state, Instant startedAt, Instant finishedAt,
    int done, int total, int failed, List<Map<String, Object>> recent, List<Map<String, Object>> failures,
    List<Object> associations, Object result, KnifeError error, RetrieveProgress.View transfer) {}
