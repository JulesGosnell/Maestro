#!/bin/sh
# smithr#1313 test stand-in for ios-host-touch: fake-helper.sh <mode> <record-file> [marker]
# Speaks the helper's line protocol for a 390x844 screen, appends every command it gets to
# <record-file>, and exits on stdin EOF like the real one. <mode>:
#   ok       answers every gesture "ok 100.0 0.2"
#   refuse   answers "refused <why>"
#   fail     answers "err <why>"
#   failhang the FIRST helper process errs; later ones never say ready (a VM still stalled)
#   failonce the FIRST helper process (no <record-file>.failed yet) never answers; later ones answer ok
#   silent   never answers
#   silentonce the FIRST helper process never answers (norn#525: the no-answer case); later ones answer ok
#   die      exits once it has a command
#   noready  says "fail no simulator" and exits
#   hang     prints nothing at all
mode=$1; record=$2
case $mode in
  noready) echo "fail no simulator"; exit 4 ;;
  hang) exec cat > /dev/null ;;
  failhang) [ -e "$record.failed" ] && exec cat > /dev/null ;;
esac
echo "ready 390 844 3 1051.17.7 fake [phone]"
while IFS= read -r line; do
  echo "$line" >> "$record"
  case $mode in
    ok) echo "ok 100.0 0.2" ;;
    refuse) echo "refused tap outside the screen" ;;
    fail) echo "err 1 of 2 messages unacknowledged, 0 failed" ;;
    failhang) : > "$record.failed"; echo "err stalled" ;;
    failonce) if [ -e "$record.failed" ]; then echo "ok 100.0 0.2"; else : > "$record.failed"; echo "err stalled"; fi ;;
    silent) : ;;
    silentonce) if [ -e "$record.failed" ]; then echo "ok 100.0 0.2"; else : > "$record.failed"; fi ;;
    die) exit 0 ;;
  esac
done
