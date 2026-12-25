# 3. EDIFACT instead of X12

**Question.** There are two large standards for EDI: X12, mostly used in North America, and UN/EDIFACT, used in most
other places. Which one do the retailers in this project send?

**Decision.** UN/EDIFACT, directory D.01B.

**Why.** The [terms of X12](https://x12.org/products/ip-use) ask for a licence when software uses the standard, and that
includes its segments, its codes and schemas made from it. A public repository should not take that risk. UN/EDIFACT
comes from the United Nations and is [free of charge for everyone](https://digitallibrary.un.org/record/634547). This is
how we read the terms; it is not legal advice.

**What else was possible**

- *X12 with a licence.* Everyone who copies the repository would have to ask themselves the same question again.
- *A format of our own.* Free, but then nothing about real EDI is left: separators, envelopes, counts, code lists and
  answers per message are the point of the gateway.

Little is lost, because the messages have a counterpart on the other side:

| Here | X12 | What it is |
|---|---|---|
| ORDERS | 850 | a purchase order |
| CONTRL | 997 | which messages of a file were taken in |
| ORDRSP | 855 | yes or no to an order |

**What it costs**

- Someone who knows X12 has to learn other names.
- To work with a retailer that sends X12, the gateway would need a second reader and writer. The order and inventory
  services would not change, because they never see EDI.
