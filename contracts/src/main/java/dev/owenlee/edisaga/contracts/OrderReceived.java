package dev.owenlee.edisaga.contracts;

import java.time.Instant;
import java.util.List;

/** A translated order. The lines are sorted by line number. */
public record OrderReceived(Instant cancelAt, List<OrderLine> lines) {}
