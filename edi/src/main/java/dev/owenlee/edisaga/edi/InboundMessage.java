package dev.owenlee.edisaga.edi;

import java.util.List;

/**
 * One message of a file. Of one longer than {@link InterchangeReader#LARGEST_MESSAGE} only the start is here.
 *
 * @param position          place in the file, from 1
 * @param type              for example ORDERS:D:01B:UN
 * @param singleMessageText a complete interchange with the original separators and only this message
 * @param errors            what is wrong with the envelope of the message; its content is not checked yet
 */
public record InboundMessage(int position, String reference, String type, List<Segment> segments,
                             String singleMessageText, List<FormatError> errors) {}
