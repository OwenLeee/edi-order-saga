#!/usr/bin/env bash
# run.sh NAME|all
set -euo pipefail

cd "$(dirname "$0")"
all="bad-message same-file-twice same-po-two-files translator-stopped"

case " $all all " in
  *" ${1:-nothing} "*) ;;
  *)
    echo "say what to break: all, or one of: $all" >&2
    exit 2
    ;;
esac

if [ "$1" != all ]; then
  exec "./$1.sh"
fi

summary=""
failed=0
for name in $all; do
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
