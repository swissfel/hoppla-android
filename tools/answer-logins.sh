#!/bin/bash
# Answer Hoppla's login dialogs against tools/fake_hopx.py (password "secret", code 123456)
# until the app is connected or a page is open; prints each dialog it answered.
U="python3 $(dirname "$0")/ui.py"
for i in $(seq 1 ${1:-40}); do
  T=$($U texts)
  echo "$T" | grep -q "● Connected\|PSI browser\|^'GO'" && { echo "connected"; exit 0; }
  if echo "$T" | grep -q "^'CANCEL'"; then
    Q=$(echo "$T" | grep -m1 -E "Password|Verification|password" | cut -c1-70); echo "answered: $Q"
    case "$Q" in *Verification*) $U type 123456;; *) $U type secret;; esac
    $U tap OK >/dev/null; sleep 2
  fi
  sleep 1
done
echo timeout; exit 1
