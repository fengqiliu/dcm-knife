package io.dcmknife.cli.mcp;

/**
 * MCP 服务的固定信息。
 *
 * @param version serverInfo 中的版本
 * @param instructions initialize 结果中给模型的说明
 */
public record McpOptions(String version, String instructions) {}
