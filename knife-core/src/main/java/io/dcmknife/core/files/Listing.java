package io.dcmknife.core.files;

import java.util.List;

/** 一个目录的内容。已在文件系统根时 {@code parent} 为 null；超过上限时 {@code truncated} 为真。 */
public record Listing(String path, String parent, List<FileEntry> entries, boolean truncated) {}
