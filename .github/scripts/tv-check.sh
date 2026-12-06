#!/usr/bin/env bash
# Usage: tv-check.sh <apk to check>
# The user's path on Android TV with the remote only: D-pad keys and OK, never a tap. Launched from the TV launcher,
# find an album, open it, play a track, pause and resume, seek, reach the settings.
set -u
apk="$1"
here="$(dirname "$0")"
# From the APK itself, so a new applicationId needs no edit here.
package="$("$(ls "$ANDROID_HOME"/build-tools/*/aapt | tail -1)" dump badging "$apk" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")"
echo "Package $package"

adb shell getprop ro.build.version.release
adb shell getprop ro.product.cpu.abilist
adb shell pm list features | grep -E "leanback|touchscreen" || true
# The TV image allows no adb root to switch the system to Russian, so this check runs in English, the default.

fail() {
  adb exec-out screencap -p > screen-tv-failed.png
  adb shell pidof "$package" || echo "The app is not running"
  adb logcat -d -b crash
  adb logcat -d | grep -E "AndroidRuntime|$package|ExoPlayer" | tail -40
  adb logcat -d -s peerlude:I | tail -20
  echo "Texts on screen:"; adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | head -40
  echo "::error::$1"
  exit 1
}
# Remote keys: UP, DOWN, LEFT, RIGHT, CENTER, BACK.
key() { python3 "$here/dpad.py" press "$@"; sleep 1; }
dpad() { python3 "$here/dpad.py" "$@"; }
screen() { adb shell uiautomator dump /sdcard/ui.xml > /dev/null; adb shell cat /sdcard/ui.xml; }
metric() {
  echo "METRIC $1=$(($(date +%s) - $2))" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
}
# The position "m:ss / m:ss", which the player bar's progress and the full player's seek bar describe, in seconds.
position() {
  screen | grep -o 'content-desc="[0-9]*:[0-9]* / [^"]*"' | head -1 | sed -E 's/content-desc="([0-9]+):([0-9]+) .*/\1 \2/' |
    awk '{ print $1 * 60 + $2 }'
}
playing() { screen | grep -q 'content-desc="Pause"'; }
# Onto the tabs: a rail on the left on a TV, a bar below on a portrait screen. From the player bar, up into the
# content first.
tabs() {
  local t="My vibe|Search|Library"
  dpad "$t" LEFT 6 || { key UP; dpad "$t" LEFT 6; } || dpad "$t" DOWN 20
}
# Along the tabs to $1: down or up the rail, or along the bar.
tab() { dpad "$1" DOWN 3 || dpad "$1" UP 3 || dpad "$1" RIGHT 4 || dpad "$1" LEFT 4; }
# To the album showing $1 in a grid of covers: down to the first album (its "artist · year" line), then row by row,
# along each row and back.
album() {
  dpad "$1| · 19| · 20" DOWN 15 || return 1
  for _ in $(seq 6); do
    dpad "$1" RIGHT 5 && return 0
    dpad "$1" LEFT 5 && return 0
    key DOWN
  done
  return 1
}

adb install -r "$apk" || fail "The APK does not install on Android TV"
# The TV launcher lists only apps with a LEANBACK_LAUNCHER activity; monkey starts it the same way.
adb shell cmd package query-activities -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER |
  grep -q "$package" || fail "The app is not in the Android TV launcher"
adb logcat -c
launched=$(date +%s)
adb shell monkey -p "$package" -c android.intent.category.LEANBACK_LAUNCHER 1
for _ in $(seq 20); do
  screen | grep -qE 'text="(Search|Who do you listen to\?)"' && break
  sleep 1
done || fail "No search screen after launch"
# The first launch asks for the user's taste: its grid and buttons must be reachable by remote too.
if screen | grep -q 'text="Who do you listen to'; then
  # The field may hold the focus with the keyboard up, which then takes the remote's keys; back closes it.
  adb shell dumpsys input_method | grep -q "mInputShown=true" && key BACK
  metric tv_launch_to_poll_s "$launched"
  dpad "Skip" DOWN 4 || fail "The taste poll's skip button cannot be reached by remote"
  key CENTER
  skipped=$(date +%s)
  # Then the Soulseek login, skippable by remote too: down through its two fields to the skip button.
  for _ in $(seq 10); do
    screen | grep -q 'text="Log in to Soulseek"' && break
    sleep 1
  done || fail "No Soulseek login after the taste poll"
  adb shell dumpsys input_method | grep -q "mInputShown=true" && key BACK
  dpad "Skip" DOWN 5 || fail "The Soulseek login's skip button cannot be reached by remote"
  key CENTER
  for _ in $(seq 10); do
    screen | grep -q 'text="Search"' && break
    sleep 1
  done
  metric tv_poll_skip_to_ui_s "$skipped"
else
  # Without the poll; with it, the remote's presses through the poll would count as the app's time.
  metric tv_launch_to_ui_s "$launched"
fi
adb exec-out screencap -p > screen-tv-start.png
# Read now: the log's ring buffer has rotated past the app's start by the time a phone sings through the TV.
tv_port=$(adb logcat -d -s peerlude | grep -oE 'tv receiver: listening on port [0-9]+' | tail -1 | grep -oE '[0-9]+$')

echo "::group::Search with the remote"
# The app opens on "My vibe": over to the tabs, along them to the search tab, then into its field.
tabs || fail "The tabs cannot be reached by remote"
tab "Search" || fail "The search tab cannot be reached by remote"
key CENTER
# The microphone sits right of the field: up from the chips can land on it, and left from there is the field.
dpad "Search field" RIGHT 4 || dpad "Search field" UP 1 || dpad "Search field" LEFT 1 || dpad "Search field" UP 10 ||
  dpad "Search field" DOWN 6 ||
  fail "The search field cannot be reached by remote"
# Voice search: right from the empty field reaches the microphone beside it, and OK starts the TV's recognizer, which
# listens through the remote. The emulator cannot speak, so back closes it unheard. No recognizer, no microphone.
if screen | grep -q 'content-desc="Voice search"'; then
  adb shell dumpsys input_method | grep -q "mInputShown=true" && key BACK
  dpad "Voice search" RIGHT 2 || fail "The voice search button cannot be reached by remote"
  key CENTER
  sleep 2
  echo "Voice search opened: $(adb shell dumpsys window | grep -m1 mCurrentFocus)"
  adb exec-out screencap -p > screen-tv-voice.png
  adb shell dumpsys window | grep -m1 mCurrentFocus | grep -q "$package" || key BACK
  dpad "Search field" LEFT 2 || dpad "Search field" UP 4 || dpad "Search field" DOWN 4 ||
    fail "The search field cannot be reached by remote after voice search"
else
  echo "No speech recognizer on this TV image: no voice search button"
fi
# Focus alone opens the on-screen keyboard; OK opens it when it was closed.
adb shell dumpsys input_method | grep -q "mInputShown=true" || key CENTER
adb shell input text "Pink%sFloyd%sThe%sDark%sSide%sof%sthe%sMoon"
adb exec-out screencap -p > screen-tv-query.png
# The keyboard's search key, as on the remote.
key ENTER
# Back hides the on-screen keyboard if it is still up; without one it would leave the app.
adb shell dumpsys input_method | grep -q "mInputShown=true" && key BACK
adb shell dumpsys input_method | grep -E "mInputShown"
searched=$(date +%s)
for i in $(seq 60); do
  sleep 1
  # MusicBrainz answers 503 to the runners' shared addresses at times: search again, as a user would.
  [ $((i % 15)) -eq 0 ] && dpad "Find" RIGHT 3 && key CENTER
  screen | grep -q 'text="Pink Floyd · 1973"' && break
done || fail "The catalog shows no Pink Floyd album of 1973"
metric tv_search_to_albums_s "$searched"
# A repeated search may have brought the keyboard back up, and it takes the remote's keys.
adb shell dumpsys input_method | grep -q "mInputShown=true" && key BACK
album "Pink Floyd · 1973" || fail "The album cannot be reached by remote"
adb exec-out screencap -p > screen-tv-album-focused.png
key CENTER
tapped=$(date +%s)
echo "::endgroup::"

echo "::group::Play a track with the remote"
# The album opens its tracks; OK on a track plays it.
for _ in $(seq 90); do
  sleep 1
  screen | grep -qiE 'text="[^"]*(Breathe|Time)' && break
done || fail "The album's tracks do not show"
dpad "Breathe" DOWN 12 || dpad "Breathe" RIGHT 4 || fail "No track can be reached by remote"
key CENTER
for _ in $(seq 90); do
  sleep 1
  playing && break
done || fail "The track picked by remote does not play"
metric tv_album_tap_to_sound_s "$tapped"
metric tv_launch_to_sound_s "$launched"
adb exec-out screencap -p > screen-tv-playing.png
echo "::endgroup::"

echo "::group::Pause, resume and seek with the remote"
# Pause on the player bar under the tracks, beside the part that opens the full player. The button reads "Play"
# while the track rebuffers: reach it either way, then wait for the sound to pause it.
dpad "Open the player" DOWN 25 || fail "The player bar cannot be reached by remote"
dpad "Pause|Play" RIGHT 3 || fail "The pause button cannot be reached by remote"
for _ in $(seq 30); do
  playing && break
  sleep 1
done || fail "The track does not play again after buffering"
key CENTER
sleep 2
screen | grep -q 'content-desc="Play"' || fail "OK on the pause button does not pause"
paused="$(position)"
sleep 3
[ "$(position)" = "$paused" ] || fail "The position moves while paused"
key CENTER
sleep 2
playing || fail "OK on the play button does not resume"
dpad "Open the player" LEFT 3 || fail "The player bar cannot be reached by remote"
key CENTER
sleep 2
screen | grep -q 'content-desc="Collapse the player"' || fail "OK on the player bar does not open the player"
# On a TV the player opens with the focus on pause, under the seek bar.
dpad "class:android.widget.SeekBar" UP 4 || dpad "class:android.widget.SeekBar" DOWN 6 || fail "The seek bar cannot be reached by remote"
before="$(position)"
# shellcheck disable=SC2046  # one key per word
key $(printf 'RIGHT %.0s' $(seq 10))
after=
for _ in $(seq 30); do
  sleep 1
  after="$(position)"
  [ "${after:-0}" -ge $((before + 15)) ] && playing && break
done || fail "Right on the seek bar does not seek forward: ${before}s, then ${after}s"
echo "Seek by remote: ${before}s to ${after}s"
adb exec-out screencap -p > screen-tv-seek.png
echo "::endgroup::"

echo "::group::Karaoke on the 32-bit TV"
# The owner's Haier (32-bit) closed the app on the karaoke button: Spleeter through ONNX Runtime's 32-bit library.
dpad "Karaoke" DOWN 4 || dpad "Karaoke" RIGHT 4 || fail "The karaoke button cannot be reached by remote"
karaoke_pressed=$(date +%s)
key CENTER
for _ in $(seq 240); do
  sleep 1
  adb shell pidof "$package" > /dev/null || fail "The app closed after the karaoke button"
  adb logcat -d -s peerlude | grep -q "karaoke: sound .* after the switch" && break
  screen | grep -o 'text="Karaoke did not start[^"]*"' && fail "Karaoke failed on the TV"
done
adb logcat -d -s peerlude | grep "karaoke" | tail -6
adb logcat -d -s peerlude | grep -q "karaoke: sound .* after the switch" || fail "Karaoke gave no sound on the TV in 4 minutes"
metric tv_karaoke_tap_to_sound_s "$karaoke_pressed"
# The first switch on a 32-bit device runs the model once in a process of its own (playback/KaraokeProbe.kt).
probe_ms=$(adb logcat -d -s peerlude | grep -oE 'karaoke model: probe passed in [0-9]+' | grep -oE '[0-9]+$' | tail -1)
[ -n "$probe_ms" ] || fail "Karaoke on the 32-bit TV skipped the probe in its own process"
echo "METRIC tv_karaoke_probe_ms=$probe_ms" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
echo "METRIC tv_karaoke_rtf=$(adb logcat -d -s peerlude | grep -oE 'karaoke chunk: .* rtf [0-9.]+' | grep -oE '[0-9.]+$' |
  sort -n | awk '{ a[NR] = $1 } END { if (NR) print a[int((NR + 1) / 2)]; else print "none" }')" |
  tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
dpad "Original" DOWN 2 || fail "No button to turn karaoke off"
key CENTER
echo "::endgroup::"

echo "::group::Settings with the remote"
# Back collapses the full player to the album, under which are the tabs.
key BACK
screen | grep -q 'content-desc="Collapse the player"' && fail "Back does not collapse the player"
# The settings open from the library tab's corner: to the tabs, along to the library, over to its gear.
tabs || fail "The tabs cannot be reached by remote"
tab "Library" || fail "The library tab cannot be reached by remote"
key CENTER
sleep 1
adb exec-out screencap -p > screen-tv-library.png
# From the rail into the library, then up to the gear in its corner.
key RIGHT
dpad "Settings" UP 20 || fail "The library's settings button cannot be reached by remote"
key CENTER
# Up climbs to the first field, then down passes every field, scrolling, to the buttons. No field may catch the
# remote or pop the keyboard up.
# The settings open with the focus on the rail beside them: over into them first.
key RIGHT
dpad "Login" DOWN 20 || dpad "Login" UP 20 || fail "The settings fields cannot be climbed by remote"
dpad "Save" DOWN 20 || fail "The save button cannot be reached by remote"
adb shell dumpsys input_method | grep -q "mInputShown=true" && fail "Passing the fields by remote opened the keyboard"
adb exec-out screencap -p > screen-tv-settings.png
playing || fail "The track stopped while moving around the settings"
echo "::endgroup::"

echo "::group::My vibe with the remote"
# The vibe button glows round its focus; the remote must reach it from the tabs.
# Back from the settings to the library, whose rail leads on: the settings' own texts name the tabs too.
key BACK
tabs || fail "The tabs cannot be reached by remote"
tab "My vibe" || fail "The vibe tab cannot be reached by remote"
key CENTER
dpad "Listen" RIGHT 4 || dpad "Listen" UP 20 || fail "The vibe button cannot be reached by remote"
sleep 2
adb exec-out screencap -p > screen-tv-vibe.png
echo "::endgroup::"

echo "::group::A phone sings through this TV"
# The phone's stream (cast/TvSender.kt) from the runner, through the emulator's UDP redirect to the TV's receiver.
# The TV pauses its own track, shows the phone's track and lyrics, plays the stream and answers how long it holds it.
[ -n "$tv_port" ] || fail "The TV receiver did not start"
adb emu redir add "udp:47017:$tv_port"
python3 -I "$here/tv-sing.py" 127.0.0.1 47017 8 | tee tv-sing.txt &
sleep 4
screen | grep -q 'text="CI singer"' || fail "The TV does not show the phone's track while it streams"
adb exec-out screencap -p > screen-tv-sing.png
wait
grep '^METRIC' tv-sing.txt >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
adb logcat -d -s peerlude | grep "tv receiver" | tail -5
sleep 4
screen | grep -q 'text="CI singer"' && fail "The TV still shows the phone's track after the phone stopped"
playing && fail "The TV's own track played on under the phone's stream"
echo "::endgroup::"
adb shell pidof "$package" > /dev/null || fail "The app died on Android TV"
echo "Played and controlled a track with the remote only."
