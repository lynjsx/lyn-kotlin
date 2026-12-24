#!/bin/sh
# Takes a newer version of Lyn Java's server into java/ and resources/: see README.md.
#   ./update.sh PATH-TO-A-CHECKOUT-OF-LYN-JAVA OLD-TAG NEW-TAG
set -eu
[ $# = 3 ] || { sed -n '2,3p' "$0"; exit 1; }
here=$(cd "$(dirname "$0")" && pwd)
from=$(cd "$1" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
for tag in "$2" "$3"; do
  mkdir -p "$work/$tag"
  git -C "$from" archive "$tag" src/main/java src/main/resources | tar -x -C "$work/$tag" --strip-components 2
  # .lynj files are .lynk files here
  find "$work/$tag" -name '*.lynj' | while read -r f; do mv "$f" "${f%.lynj}.lynk"; done
  find "$work/$tag" -type f \( -name '*.java' -o -name '*.lynk' -o -name '*.json' \) | while read -r f; do
    sed -E -f "$here/names.sed" "$f" > "$work/one" && cat "$work/one" > "$f"
  done
done
bad=0
(cd "$work/$3" && find . -type f) | sort > "$work/files"
while read -r f; do
  if [ -f "$here/$f" ]; then
    [ -f "$work/$2/$f" ] || { echo "both have it now:  $f"; bad=1; continue; }
    cmp -s "$work/$2/$f" "$work/$3/$f" && continue
    if git merge-file -L here -L "$2" -L "$3" "$here/$f" "$work/$2/$f" "$work/$3/$f"; then echo "merged:            $f"; else echo "look at it:        $f"; bad=1; fi
  elif [ ! -f "$work/$2/$f" ]; then
    mkdir -p "$(dirname "$here/$f")"; cp "$work/$3/$f" "$here/$f"; echo "new:               $f"
  elif ! cmp -s "$work/$2/$f" "$work/$3/$f"; then
    echo "left out, changed: $f"
  fi
done < "$work/files"
(cd "$work/$2" && find . -type f) | sort | while read -r f; do [ -f "$work/$3/$f" ] || [ ! -f "$here/$f" ] || echo "gone in $3: $f"; done
exit $bad
