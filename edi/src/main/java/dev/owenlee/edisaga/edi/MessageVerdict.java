package dev.owenlee.edisaga.edi;

import java.util.List;

/** What we say about one message in a CONTRL: taken in when there are no errors, refused otherwise. */
public record MessageVerdict(String reference, String type, List<FormatError> errors) {}
