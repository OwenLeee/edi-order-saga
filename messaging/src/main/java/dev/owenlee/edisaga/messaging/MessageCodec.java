package dev.owenlee.edisaga.messaging;

import dev.owenlee.edisaga.contracts.Envelope;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Messages to JSON and back. */
public final class MessageCodec {

  // A field that a newer sender added must not break an older reader.
  private final JsonMapper json = JsonMapper.builder()
      .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .build();

  public String write(Envelope<?> message) {
    return json.writeValueAsString(message);
  }

  /** The type of the body, for a topic with more than one; "" when the text is not a message of ours. */
  public String typeOf(String text) {
    try {
      return typeOf(json.readTree(text));
    } catch (JacksonException e) {
      return "";
    }
  }

  private static String typeOf(JsonNode tree) {
    return tree == null ? "" : tree.path("type").asString("");
  }

  /** IllegalArgumentException when the text is not a message, or holds another type of body. */
  public <T> Envelope<T> read(String text, Class<T> bodyType) {
    try {
      JsonNode tree = json.readTree(text);
      String type = typeOf(tree);
      if (!type.equals(bodyType.getSimpleName())) {
        throw new IllegalArgumentException(
            "expected a message of type " + bodyType.getSimpleName() + " but got '" + type + "'");
      }
      JavaType envelope = json.getTypeFactory().constructParametricType(Envelope.class, bodyType);
      Envelope<T> message = json.treeToValue(tree, envelope);
      if (message.messageId() == null || message.retailer() == null || message.poNumber() == null
          || message.body() == null) {
        throw new IllegalArgumentException("a " + type + " message without an id, retailer, PO number or body");
      }
      return message;
    } catch (JacksonException e) {
      throw new IllegalArgumentException("not a readable message: " + e.getOriginalMessage(), e);
    }
  }
}
