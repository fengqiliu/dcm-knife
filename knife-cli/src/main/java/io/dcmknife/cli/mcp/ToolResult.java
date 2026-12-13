package io.dcmknife.cli.mcp;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 一次工具调用的结果。
 *
 * @param structured 结构化结果（命令 {@code --format json} 的完整外层结构），同时以紧凑 JSON 文本放进 content
 * @param isError 命令失败（{@code ok: false}）时为真
 * @param meta 结果的 {@code _meta}，没有时为 null
 */
public record ToolResult(ObjectNode structured, boolean isError, ObjectNode meta) {}
