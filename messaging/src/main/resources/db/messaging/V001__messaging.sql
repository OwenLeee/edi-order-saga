-- Messages that wait to be sent to Kafka. Written together with the change they tell about.
create table outbox (
  id          bigint generated always as identity primary key,
  topic       text        not null,
  message_key text        not null,
  message_id  uuid        not null unique,
  payload     text        not null,
  created_at  timestamptz not null default now(),
  sent_at     timestamptz
);

create index outbox_waiting on outbox (id) where sent_at is null;

-- Messages that a consumer has already handled.
create table processed_message (
  consumer     text        not null,
  message_id   uuid        not null,
  processed_at timestamptz not null default now(),
  primary key (consumer, message_id)
);
