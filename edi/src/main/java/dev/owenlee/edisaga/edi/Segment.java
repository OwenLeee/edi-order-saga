package dev.owenlee.edisaga.edi;

import java.util.List;

/**
 * One segment of a message.
 *
 * @param position place in the message; UNH is 1
 * @param elements per data element its components
 */
public record Segment(String tag, int position, List<List<String>> elements) {

  /** Element and component count from 1; "" when absent. */
  public String get(int element, int component) {
    if (element > elements.size() || component > elements.get(element - 1).size()) {
      return "";
    }
    return elements.get(element - 1).get(component - 1);
  }
}
