#!/usr/bin/env bash
# run.sh NAME...|all
set -euo pipefail

cd "$(dirname "$0")"
all="bad-message same-file-twice same-po-two-files translator-stopped
kill-inventory kill-order kill-shipment kafka-restart restart-across-cancel-date slow-consumer poison-message
carrier-rejects carrier-booked-but-timeout carrier-ignores-some carrier-cancel-fails carrier-books-late carrier-down"
all="${all//$'\n'/ }"

names="$*"
[ "$names" != all ] || names="$all"
for name in ${names:-nothing}; do
  case " $all " in
    *" $name "*) ;;
    *)
      echo "say what to break: all, or some of: $all" >&2
      exit 2
      ;;
  esac
done

if [ $# -eq 1 ] && [ "$1" != all ]; then
  exec "./$1.sh"
fi

summary=""
failed=0
for name in $names; do
  if "./$name.sh"; then
    summary="$summary  PASS $name
"
  else
    summary="$summary  FAIL $name
"
    failed=$((failed + 1))
  fi
done
../demo down >/dev/null 2>&1
printf 'Summary\n%s' "$summary"
[ "$failed" -eq 0 ]
