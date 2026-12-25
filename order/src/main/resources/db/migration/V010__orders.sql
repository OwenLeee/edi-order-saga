-- One row per order. A PO number belongs to a retailer; two retailers may use the same one.
create table purchase_order (
  id           bigint generated always as identity primary key,
  retailer     text        not null,
  po_number    text        not null,
  state        text        not null check (state in ('RESERVING', 'CONFIRMED', 'REJECTED')),
  cancel_at    timestamptz not null,
  lines        jsonb       not null,
  content_hash text        not null,
  version      int         not null default 0,   -- number of the last command sent for this order
  reason       text,
  opened_by    text        not null,             -- the EDI message that opened it
  created_at   timestamptz not null default now(),
  updated_at   timestamptz not null default now(),
  unique (retailer, po_number)
);

-- EDI messages to answer when their order ends.
create table awaiting_answer (
  edi_message_id text primary key,
  order_id       bigint not null references purchase_order
);

create index awaiting_answer_order on awaiting_answer (order_id);

-- What happened to an order, for people.
create table timeline (
  id       bigint generated always as identity primary key,
  order_id bigint      not null references purchase_order,
  at       timestamptz not null default clock_timestamp(),
  step     text        not null,
  detail   text        not null
);

create index timeline_order on timeline (order_id, id);
