package dev.owenlee.edisaga.edi;

import java.time.Instant;
import java.util.List;

/** An order as the retailer wrote it. After {@code cancelAt} the retailer no longer wants it. */
public record EdiOrder(String poNumber, Instant cancelAt, List<EdiOrderLine> lines) {}
