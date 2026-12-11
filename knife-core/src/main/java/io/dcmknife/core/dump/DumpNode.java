package io.dcmknife.core.dump;

import java.util.List;

/**
 * tag 树中的一个元素。
 *
 * @param tag 形如 {@code (gggg,eeee)}
 * @param keyword 标准关键字；私有或未知 tag 为 null，私有创建者元素为 {@code PrivateCreator}
 * @param length 值长度（字节）；序列和长度未知时为 -1
 * @param values 解码后的值（可能被截断）；序列和大块二进制为空列表
 * @param items 序列的项目，非序列为 null
 * @param bulkData 大块二进制的说明，如 {@code <像素数据 12345 字节>}；没有时为 null
 */
public record DumpNode(
    String tag,
    String keyword,
    String vr,
    long length,
    List<String> values,
    String privateCreator,
    List<List<DumpNode>> items,
    String bulkData) {}
