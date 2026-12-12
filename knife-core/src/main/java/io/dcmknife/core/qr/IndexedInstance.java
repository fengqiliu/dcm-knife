package io.dcmknife.core.qr;

import java.nio.file.Path;

/** 索引中的一个实例，供 C-MOVE/C-GET 发送。 */
public record IndexedInstance(Path path, String sopClassUid, String sopInstanceUid, String transferSyntaxUid) {}
