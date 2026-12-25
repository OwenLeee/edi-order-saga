create table stock (
  sku               text primary key,
  starting_quantity int not null,
  available         int not null,
  check (available between 0 and starting_quantity)
);

-- The last command handled for each order, and what we answered. There is at most one reservation per order.
create table reservation (
  retailer  text not null,
  po_number text not null,
  version   int  not null,
  status    text not null check (status in ('RESERVED', 'REFUSED', 'RELEASED')),
  reason    text,
  primary key (retailer, po_number)
);

-- The pieces that are set aside for an order right now.
create table reservation_line (
  retailer  text not null,
  po_number text not null,
  sku       text not null references stock,
  quantity  int  not null check (quantity > 0),
  primary key (retailer, po_number, sku)
);
