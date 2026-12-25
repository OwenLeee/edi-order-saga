package dev.owenlee.edisaga.edi;

import java.util.List;
import java.util.Optional;

/** The order is present exactly when there are no errors. The PO number may be known although other things are wrong. */
public record OrdersResult(Optional<String> poNumber, Optional<EdiOrder> order, List<FormatError> errors) {}
