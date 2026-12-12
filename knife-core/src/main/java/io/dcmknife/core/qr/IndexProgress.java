package io.dcmknife.core.qr;

/**
 * 一次索引同步的计数。
 *
 * @param scanned 遍历到的文件数（不含 {@code .part} 临时文件）
 * @param indexed 本次新解析并写入的文件数
 * @param unchanged 路径、大小和修改时间都没变而跳过的文件数
 * @param removed 已从磁盘消失而删除的记录数
 * @param failed 无法识别为 DICOM 或读取失败的文件数
 * @param done 同步已完整结束；中途取消时为 false
 */
public record IndexProgress(long scanned, long indexed, long unchanged, long removed, long failed, long elapsedMs,
    boolean done) {}
