# Shared by the scripts in this folder. Each one starts from a clean stack, breaks something, and checks with
# expect and reconcile. Any command that fails makes the script print FAIL and end with exit code 1.
set -euo pipefail

cd "$(dirname "$0")/.."
name="$(basename "$0" .sh)"

finish() {
  result=$?
  if [ "$result" -eq 0 ]; then
    echo "PASS $name"
  else
    echo "FAIL $name"
    exit 1
  fi
}
trap finish EXIT

say() {
  echo "--- $*"
}

start_clean() {
  say "$name: starting from a clean stack"
  ./demo down >/dev/null 2>&1
  if ! ./demo up >/dev/null 2>&1; then
    echo "the stack does not start, see: ./demo up"
    return 1
  fi
}

# drop RETAILER FILE NAME: puts a file in the inbox under this name, complete from the first moment
drop() {
  cp "$2" "data/inbox/$1/$3.tmp"
  mv "data/inbox/$1/$3.tmp" "data/inbox/$1/$3"
}

demo() {
  ./demo "$@"
}

# For the scripts that need the carrier to be asked again soon, and our lists to be compared often.
impatient() {
  export DEMO_FIRST_RETRY=3s DEMO_LONGEST_RETRY=10s DEMO_CARRIER_CHECK=5s
}

compose() {
  if docker compose version >/dev/null 2>&1; then
    docker compose "$@"
  else
    docker-compose "$@"
  fi
}

# container SERVICE: its name
container() {
  echo "edi-order-saga-$1-1"
}

# number NAME: one of the numbers of status
number() {
  ./demo status | tr -s ' ' '\n' | awk -v name="$1" 'before == name && /^-?[0-9]+$/ { print } { before = $0 }'
}

# ends_well name=number ...: waits for these numbers, and nothing is left over
ends_well() {
  demo expect --wait 240 "$@" inProgress=0 deadLetters=0 needsAttention=0
  demo reconcile
}
