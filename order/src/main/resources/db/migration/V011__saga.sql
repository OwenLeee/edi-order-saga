-- An order now also needs a transport, and steps that are done can be undone.
alter table purchase_order drop constraint purchase_order_state_check;
alter table purchase_order add constraint purchase_order_state_check check (state in
  ('RESERVING', 'BOOKING', 'CANCELLING', 'RELEASING', 'CONFIRMED', 'REJECTED', 'CANCELLED'));

-- All of them are empty once the order has ended.
alter table purchase_order
  add column tries                 int not null default 0,   -- how often the carrier gave no answer to the last command
  add column retry_at              timestamptz,              -- when that command is sent again because of it
  add column reply_due_at          timestamptz,              -- when a reply to it should be there at the latest
  add column needs_attention_since timestamptz;              -- it was not there: somebody should look

update purchase_order set reply_due_at = now() where state = 'RESERVING';

create index purchase_order_open on purchase_order (id)
  where state in ('RESERVING', 'BOOKING', 'CANCELLING', 'RELEASING');
