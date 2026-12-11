package io.dcmknife.core.scu;

import java.util.List;
import org.dcm4che3.net.pdu.PresentationContext;

/** 一个关联要发送的文件和它提议的表示上下文。 */
public record StoreBatch(List<PresentationContext> pcs, List<StoreItem> items) {}
