#!/bin/sh
# started by Homebrew Channel at boot (init.d 83-play-tracker-tv): one copy at a time. Remove: rm /var/lib/webosbrew/init.d/83-play-tracker-tv
P=/tmp/play-tracker-tv.pid
[ -f $P ] && kill "$(cat $P)" 2>/dev/null
nohup node /media/developer/play-tracker-tv/play-tracker-tv.js >/dev/null 2>&1 </dev/null &
echo $! > $P
