-- One database per service, and a user that can only connect to its own. There are no passwords: PostgreSQL trusts
-- everyone who can reach it, and only this machine can.
create user gateway;
create user orders;
create user inventory;
create user shipment;
create user demo_reader;
alter user demo_reader set default_transaction_read_only = on;

create database gateway owner gateway;
create database orders owner orders;
create database inventory owner inventory;
create database shipment owner shipment;

revoke connect on database postgres, template1, gateway, orders, inventory, shipment from public;
grant connect on database gateway to gateway, demo_reader;
grant connect on database orders to orders, demo_reader;
grant connect on database inventory to inventory, demo_reader;
grant connect on database shipment to shipment, demo_reader;

-- demo_reader sees every table of every service, also those that are made later.
\connect gateway
alter default privileges for user gateway in schema public grant select on tables to demo_reader;
\connect orders
alter default privileges for user orders in schema public grant select on tables to demo_reader;
\connect inventory
alter default privileges for user inventory in schema public grant select on tables to demo_reader;
\connect shipment
alter default privileges for user shipment in schema public grant select on tables to demo_reader;
