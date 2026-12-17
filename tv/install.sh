#!/bin/sh
# Installs the Playd TV watcher on the LG TV (root SSH, Homebrew Channel) and starts it; it then starts at every boot.
# Usage:
#   TV_HOST=<tv-ip> SHIELD_HOST=<shield-ip> [CONSOLES=2=xbox,3=ps5,4=switch] [TV_KEY=~/.ssh/key] tv/install.sh
#   TV_HOST=<tv-ip> tv/install.sh remove
# Without CONSOLES the watcher finds the consoles from the TV's input names (PS5/PlayStation, Xbox, Switch); CONSOLES maps HDMI numbers
# to ps5, xbox or switch instead. Other inputs (the SHIELD's) are ignored. No secret goes to the TV.
set -eu
TV=${TV_HOST:?set TV_HOST to the TV address}
KEYOPT=""; [ -n "${TV_KEY:-}" ] && KEYOPT="-i $TV_KEY -o IdentitiesOnly=yes"
tv() { ssh $KEYOPT -o BatchMode=yes -o ConnectTimeout=8 -o LogLevel=ERROR root@"$TV" "$@"; }
D=/media/developer/play-tracker-tv
LINK=/var/lib/webosbrew/init.d/83-play-tracker-tv
if [ "${1:-}" = remove ]; then
  tv "kill \$(cat /tmp/play-tracker-tv.pid 2>/dev/null) 2>/dev/null; rm -f $LINK /tmp/play-tracker-tv.pid; rm -rf $D; echo removed"
  exit 0
fi
SHIELD=${SHIELD_HOST:?set SHIELD_HOST to the SHIELD address}
PORT=${SHIELD_PORT:-8473}
MAP=${CONSOLES:-}
json=""
for pair in $(echo "$MAP" | tr ',' ' '); do
  n=${pair%%=*}; c=${pair#*=}
  case $n in [1-4]) ;; *) echo "install: bad HDMI number in '$pair' (1-4)" >&2; exit 2 ;; esac
  case $c in ps5|xbox|switch) ;; *) echo "install: bad console in '$pair' (ps5, xbox or switch)" >&2; exit 2 ;; esac
  json="$json${json:+,}\"$n\":\"$c\""
done
case $SHIELD in *[!A-Za-z0-9.:-]*|"") echo "install: bad SHIELD_HOST" >&2; exit 2 ;; esac
DIR=$(cd "$(dirname "$0")" && pwd)
tv "mkdir -p $D"
tv "cat > $D/play-tracker-tv.js.new && node --check $D/play-tracker-tv.js.new && mv $D/play-tracker-tv.js.new $D/play-tracker-tv.js" < "$DIR/play-tracker-tv.js"
printf '{"receiver":"http://%s:%s","consoles":{%s}}\n' "$SHIELD" "$PORT" "$json" | tv "cat > $D/config.json"
tv "cat > $D/start.sh" < "$DIR/start.sh"
tv "chmod 755 $D/start.sh && ln -sf $D/start.sh $LINK && sh $D/start.sh && sleep 2 && tail -n 1 /tmp/play-tracker-tv.log"
