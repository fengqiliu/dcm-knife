package io.dcmknife.core.stgcmt;

/** 承诺请求中的一项（Referenced SOP Sequence 的一个条目）。 */
public record CommitItem(String sopClassUid, String sopInstanceUid) {}
