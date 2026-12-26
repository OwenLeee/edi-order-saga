-- The last command handled for each order, and what came out of it. An order has at most one booking.
create table shipment (
  retailer          text        not null,
  po_number         text        not null,
  version           int         not null,
  status            text        not null
    check (status in ('BOOKING', 'BOOKED', 'REFUSED', 'CANCELLING', 'CANCELLED')),
  booking_key       uuid unique,             -- null: the carrier was never asked
  carrier_reference text,
  booked_at         timestamptz,             -- by the carrier's clock
  reason            text,
  updated_at        timestamptz not null default now(),
  primary key (retailer, po_number)
);

-- Comparisons with the carrier's list that got through to the end.
create table carrier_check (
  id              bigint generated always as identity primary key,
  started_at      timestamptz not null,
  finished_at     timestamptz not null,
  cancelled_again int         not null
);
