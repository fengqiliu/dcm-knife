package io.dcmknife.core.files;

import java.time.Instant;

/** 目录中的一项。{@code path} 为绝对路径；目录的 {@code size} 为 -1。 */
public record FileEntry(String name, String path, boolean directory, long size, Instant modified) {}
