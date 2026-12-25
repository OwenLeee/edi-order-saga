-- Every file that was read. The same bytes from the same retailer are one file, however often they arrive.
create table received_file (
  receipt_no        bigint generated always as identity primary key,
  retailer          text        not null,
  file_name         text        not null,
  sha256            text        not null,
  control_reference text        not null,
  status            text        not null check (status in ('TAKEN_IN', 'REFUSED')),
  error_code        text,
  error_text        text,
  message_count     int         not null,
  times_received    int         not null default 1,
  received_at       timestamptz not null default now(),
  unique (retailer, sha256)
);

-- Every message of those files, and what we said about it.
create table edi_message (
  edi_message_id text primary key,
  receipt_no     bigint      not null references received_file,
  position       int         not null,
  reference      text        not null,
  message_type   text        not null,
  po_number      text,
  status         text        not null check (status in ('ACCEPTED', 'REFUSED')),
  errors         jsonb       not null,
  received_at    timestamptz not null default now()
);

create index edi_message_receipt on edi_message (receipt_no);

-- Answers to the retailers. Saved first, then written to the outbox folder; written_at is set after that.
create table reply_file (
  id             bigint generated always as identity primary key,
  retailer       text        not null,
  file_name      text        not null,
  kind           text        not null check (kind in ('CONTRL', 'ORDRSP')),
  receipt_no     bigint      not null references received_file,
  edi_message_id text references edi_message,
  content        text        not null,
  created_at     timestamptz not null default now(),
  written_at     timestamptz,
  unique (retailer, file_name)
);

create index reply_file_waiting on reply_file (id) where written_at is null;
create index reply_file_receipt on reply_file (receipt_no);
create index reply_file_message on reply_file (edi_message_id);
