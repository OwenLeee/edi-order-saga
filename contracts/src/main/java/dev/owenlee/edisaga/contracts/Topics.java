package dev.owenlee.edisaga.contracts;

/** Every topic name in one place. */
public final class Topics {

  /** Each EDI message as it arrived. Kept for 7 days. */
  public static final String EDI_RAW = "edi.messages.raw";
  /** Translated orders. */
  public static final String ORDERS_INBOUND = "orders.inbound";
  public static final String INVENTORY_COMMANDS = "inventory.commands";
  public static final String INVENTORY_REPLIES = "inventory.replies";
  public static final String SHIPMENT_COMMANDS = "shipment.commands";
  public static final String SHIPMENT_REPLIES = "shipment.replies";
  /** How each order ended, for the answer to the retailer. */
  public static final String ORDER_OUTCOMES = "orders.outcomes";

  public static final int PARTITIONS = 6;

  private Topics() {}

  /** Where a consumer group puts the messages of a topic that it cannot handle. */
  public static String deadLetters(String topic, String group) {
    return topic + "." + group + ".dlt";
  }
}
