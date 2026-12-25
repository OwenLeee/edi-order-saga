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
