-- What each accepted message was translated to. A later stage compares it with a new translation.
create table translation (
  edi_message_id text primary key,
  body           jsonb       not null,
  translated_at  timestamptz not null default now()
);
