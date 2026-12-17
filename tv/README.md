# Playd TV watcher

A small service for the LG TV (webOS 5, rooted, Homebrew Channel) that tells Playd on the SHIELD to fetch soon after you stop
playing a console, instead of waiting for the hourly job (and, for the PS5, the 3-hour titles interval).

## How it decides

- It follows the foreground app, the main video sink and the TV's power state by luna subscription (as `~/dev/input-home`
  does). Nothing is polled, `eim/getHDMISignalInfo` is never called, and no input device is grabbed.
- A console session is its HDMI input on screen **with a picture**. It ends when the picture stays away 8 s (console off or
  asleep), another input or app comes on screen, or the TV goes to standby or turns its screen off (`Screen Saver` counts as on).
- If the picture was there for at least 2 minutes, it POSTs `{"console":"ps5"|"xbox"|"switch"}` to the SHIELD's
  `/v1/refresh`, retrying with backoff for about 15 minutes if the SHIELD can't be reached.
- The SHIELD books one early collect run 3 minutes later (time for the console to upload its play time), at most one every
  10 minutes. A PS5 nudge forces the PSN titles fetch unless it ran in the last 10 minutes.

The log is `/tmp/play-tracker-tv.log`: one line at start, one per session end and one per answer from the SHIELD.

## Install

```sh
TV_HOST=<tv-ip> SHIELD_HOST=<shield-ip> [CONSOLES=2=xbox,3=ps5,4=switch] [TV_KEY=~/.ssh/key] tv/install.sh
TV_HOST=<tv-ip> tv/install.sh remove
```

At start it reads the TV's input names once (`eim/getAllInputStatus`: the input label, the detected brand and the HDMI-CEC name) and takes inputs named PS5/PlayStation, Xbox or Switch as consoles; `CONSOLES` overrides that with a fixed map. Other inputs (the SHIELD's) are ignored. It goes in
`/media/developer/play-tracker-tv` with its `config.json`, and `/var/lib/webosbrew/init.d/83-play-tracker-tv` starts it at
boot. No token or other secret is stored on the TV: `/v1/refresh` only books a run.

## Test

```sh
node tv/test.js
```
