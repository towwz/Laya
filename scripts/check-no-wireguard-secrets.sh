#!/usr/bin/env bash
# Fails when anything that looks like WireGuard key material or a profile is about to ship:
# tracked files (what a push would publish), and, given a path, a built .app/.dmg tree including
# the contents of every jar in it. Prints only file names, never the matching text.
set -euo pipefail

key='(PrivateKey|PresharedKey)[[:space:]]*=[[:space:]]*[A-Za-z0-9+/]{42,43}='
found=0

report() { echo "WireGuard secret material: $1" >&2; found=1; }

# 1. Tracked (and staged) files.
while IFS= read -r -d '' f; do
  case "$f" in
    *.conf|*.key) report "$f (profile/key file is tracked)";;
  esac
  [ -f "$f" ] && grep -EqI "$key" "$f" 2>/dev/null && report "$f"
done < <(git ls-files -z --cached)

# 2. A build output, if given (an .app directory or a mounted dmg).
if [ "${1:-}" != "" ]; then
  while IFS= read -r -d '' f; do
    case "$f" in
      *.jar|*.zip)
        if unzip -Z1 "$f" 2>/dev/null | grep -Eq '\.conf$'; then report "$f (contains a .conf)"; fi
        if unzip -p "$f" 2>/dev/null | LC_ALL=C grep -Eqa "$key"; then report "$f"; fi;;
      *.conf) report "$f";;
      *) LC_ALL=C grep -Eqa "$key" "$f" 2>/dev/null && report "$f";;
    esac
  done < <(find "$1" -type f -print0)
fi

if [ "$found" -ne 0 ]; then exit 1; fi
echo "No WireGuard key material found."
