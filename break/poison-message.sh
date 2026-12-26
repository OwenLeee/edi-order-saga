#!/usr/bin/env bash
# One order makes the inventory service fail each time. It must not hold up the others, and must not get lost.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
in_inventory() {
  docker exec "$(container postgres)" psql -q -U postgres -d inventory -c "$1"
}
say "a mistake in the database: nobody can take HA-1020 any more"
in_inventory "alter table stock add constraint a_mistake
  check (sku <> 'HA-1020' or available = starting_quantity)"
drop NORTHLINE break/files/po-poison.edi po-poison.edi
demo send --pos 20
demo expect --wait 120 deadLetters=1 confirmed=20 inProgress=1
docker logs "$(container inventory)" >data/inventory.log 2>&1
grep -m 1 ' ERROR ' data/inventory.log | cut -c1-200
demo dead-letters
say "the mistake is repaired, and the message goes back"
in_inventory "alter table stock drop constraint a_mistake"
demo dead-letters resend
ends_well confirmed=21
