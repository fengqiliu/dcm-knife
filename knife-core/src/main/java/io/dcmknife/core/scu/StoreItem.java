package io.dcmknife.core.scu;

import java.nio.file.Path;

/** 待发送的一个 DICOM 文件。 */
public record StoreItem(Path path, String sopClassUid, String sopInstanceUid, String transferSyntaxUid, long size) {}
