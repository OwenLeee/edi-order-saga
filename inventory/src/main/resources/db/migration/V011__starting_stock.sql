-- Plenty of everything, except for HA-1020: orders for that one can be refused.
insert into stock (sku, starting_quantity, available)
select 'HA-' || n, 1000000, 1000000 from generate_series(1001, 1019) as n;

insert into stock (sku, starting_quantity, available) values ('HA-1020', 200, 200);
