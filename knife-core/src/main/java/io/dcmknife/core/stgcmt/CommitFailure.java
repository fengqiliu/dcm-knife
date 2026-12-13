package io.dcmknife.core.stgcmt;

/** 承诺失败的一项：原因码和中文说明。 */
public record CommitFailure(String sopInstanceUid, String sopClassUid, int reason, String reasonText) {}
