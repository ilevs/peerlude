#!/usr/bin/env bash
# Usage: install-check.sh <apk to check> [published apk to diagnose]
set -u
apk="$1"
published="${2:-}"
package=io.github.ilevs.peerlude
activity="$package/.MainActivity"

adb shell getprop ro.build.version.release
sdk="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"

# The checks read the Russian texts, and emulators start in English, the app's default: switch the system to
# Russian, as on ilia's phone; English gets its own run below. Phone images allow adb root (TV images do not).
adb root > /dev/null; adb wait-for-device
adb shell setprop persist.sys.locale ru-RU
adb shell setprop ctl.restart zygote
sleep 10
adb wait-for-device
for _ in $(seq 60); do
  adb shell pm path android 2> /dev/null | grep -q package && adb shell dumpsys window | grep -q mCurrentFocus && break
  sleep 2
done
sleep 10
echo "System locale: $(adb shell getprop persist.sys.locale)"
adb shell getprop ro.product.cpu.abilist
adb shell getconf PAGE_SIZE
[ "${NIGHT:-}" = yes ] && adb shell cmd uimode night yes

if [ -n "$published" ] && [ -f "$published" ]; then
  echo "::group::Published APK"
  adb logcat -c
  if ! adb install -r "$published"; then
    adb logcat -d | grep -iE "PackageManager|PackageInstaller|NativeLibrary|NativeHelper" | tail -40
    echo "::warning::The published APK does not install on API $(adb shell getprop ro.build.version.sdk)"
  fi
  adb uninstall "$package" > /dev/null 2>&1 || true
  echo "::endgroup::"
fi

adb logcat -c
if ! adb install -r "$apk"; then
  adb logcat -d | grep -iE "PackageManager|PackageInstaller|NativeLibrary|NativeHelper" | tail -50
  echo "::error::The APK does not install"
  exit 1
fi

# For the voice search step, while the emulator has room: the downloads fill it up later (API 36, 2026-12-04).
adb install -r voice-stub.apk || { echo "::error::The speech recognizer stub does not install"; exit 1; }

# The app list as the user sees it, to check the launcher icon by eye.
read -r w h < <(adb shell wm size | grep -o '[0-9]*x[0-9]*' | tail -1 | tr x ' ')
adb shell input keyevent KEYCODE_HOME; sleep 3
adb shell input swipe $((w / 2)) $((h * 4 / 5)) $((w / 2)) $((h / 5)) 300; sleep 3
adb exec-out screencap -p > screen-launcher.png
# Artifacts may be out of reach for the reviewer, so the log carries a small copy.
if command -v convert > /dev/null; then
  echo "SCREEN launcher.jpg base64: $(convert screen-launcher.png -resize 360x -quality 70 jpg:- | base64 -w0)"
fi
adb shell input keyevent KEYCODE_HOME

adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1
sleep 15
if ! adb shell pidof "$package" > /dev/null; then
  adb logcat -d -b crash
  adb logcat -d | grep -E "AndroidRuntime|$package" | tail -80
  echo "::error::The app is not running 15 s after launch"
  exit 1
fi
echo "Installed and running."

# Taps the element with text $1 (the $2-th, from 0), scrolling down until it shows, then back up. Slow, short
# swipes: a fast one flings the list on, and carried the settings' proxy fields past the screen in both directions.
tap_scrolling() {
  for i in $(seq 24); do
    python3 "$here/tap.py" "$1" "${2:-0}" > /dev/null && return 0
    # Swipes start above y=480: lower, on the 640 px phone, lies the player bar, which takes the drag, not the list.
    if [ "$i" -le 12 ]; then adb shell input swipe 160 400 160 200 1000; else adb shell input swipe 160 200 160 400 1000; fi
    sleep 1
  done
  return 1
}
# Taps the library chip $1; on a phone the row scrolls sideways, so swipes it left when the chip is past the edge,
# then back.
tap_chip() {
  python3 "$here/tap.py" "=$1" > /dev/null && return 0
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  y="$(adb shell cat /sdcard/ui.xml | grep -o 'text="Альбомы"[^>]*bounds="[^"]*"' | grep -oE '[0-9]+\]"$' | tr -d ']"')"
  w="$(adb shell wm size | grep -oE '[0-9]+x' | tail -1 | tr -d x)"
  echo "Chip row: bottom $y px, screen $w px wide"
  [ -n "$y" ] || { adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | head -40; return 1; }
  y=$((y - 20))
  adb shell input swipe $((w * 4 / 5)) "$y" $((w / 5)) "$y" 500
  sleep 1
  python3 "$here/tap.py" "=$1" > /dev/null || {
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"[^>]*bounds="[^"]*"' | grep -oE '^[a-z-]+="[^"]*"|bounds="[^"]*"' | head -40
    return 1
  }
  sleep 1
  adb shell input swipe $((w / 5)) "$y" $((w * 4 / 5)) "$y" 500
}
# Play a track the way a user does: paste a magnet on the debug screen, which then shows its tracks, tap the
# track. A seeder on this host is the only peer: the app fetches the metadata from it, then streams the track.
fail() {
  echo "::endgroup::"
  adb shell pidof "$package" || echo "The app is not running"
  adb logcat -d -b crash
  adb logcat -d | grep -E "AndroidRuntime|$package|libtorrent|ExoPlayer|MediaSession" | tail -60
  # The head of a playback error, which the tail above cuts off.
  adb logcat -d -s ExoPlayerImplInternal:E | grep -E -A3 "Playback error|Caused by" | grep -v "^--" | head -40
  # What the app opened and prefetched, and how long each step took.
  adb logcat -d -s peerlude:I | tail -30
  echo "Texts on screen:"; adb shell cat /sdcard/ui.xml | grep -o 'text="[^"]*"' | head -40
  # The stats line (peers, trackers, DHT) is on the debug screen of the settings.
  python3 "$here/tap.py" "Библиотека" > /dev/null; python3 "$here/tap.py" "Настройки" > /dev/null && tap_scrolling "Отладка"; sleep 1
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null; adb shell cat /sdcard/ui.xml | grep -o 'text="Старт[^"]*"'
  adb shell ls -lR "/sdcard/Android/data/$package/files/torrent/downloads" | head -20
  adb shell dumpsys media_session | grep -E "state=|error" | head -10
  # Thread stacks show where playback is stuck; emulator images allow adb root.
  # Each step is time-boxed: with no ANR file "cat" got no argument and read stdin, hanging the job for 38 min.
  timeout 30 adb root > /dev/null 2>&1; timeout 30 adb wait-for-device; sleep 2
  timeout 10 adb shell kill -3 "$(timeout 10 adb shell pidof "$package")"; sleep 3
  timeout 30 adb shell 'f=$(ls -t /data/anr/* 2>/dev/null | head -1); [ -n "$f" ] && cat "$f"' < /dev/null | grep -A20 -E '^"(main|ExoPlayer|Loader|pool|DefaultDispatcher)' | head -300
  echo "::error::$1"
  exit 1
}
# Starts the app and opens <magnet> from the debug screen of the settings, as a user checking a magnet does.
# The album's tracks then show over the debug screen; back returns to it.
open_magnet() {
  adb shell am force-stop "$package"
  adb logcat -c
  adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1
  for _ in $(seq 20); do
    python3 "$here/tap.py" "Библиотека" > /dev/null; python3 "$here/tap.py" "Настройки" > /dev/null && break
    sleep 1
  done || fail "No settings button on the library tab"
  tap_scrolling "Отладка" || fail "No debug button in the settings"
  # A slow emulator can drop keys typed while its keyboard still opens, or the tap before focus: tap and type again.
  for typing in 1 2 3; do
    python3 "$here/tap.py" "Magnet-ссылка" > /dev/null || [ "$typing" != 1 ] || fail "No magnet field on the debug screen"
    sleep 2
    # shellcheck disable=SC2046  # one key code per word: end of the line, then delete back
    [ "$typing" = 1 ] || adb shell input keyevent 123 $(printf '67 %.0s' $(seq 250))
    # Quoted for the device's shell: the magnet holds "?" and "&".
    adb shell "input text '$1'"
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml | grep -qF "text=\"${1//&/&amp;}\"" && break
    echo "Typed: $(adb shell cat /sdcard/ui.xml | grep -oE 'text="magnet[^"]*"')"
  done
  # Back hides the keyboard; without a keyboard it would leave the screen.
  adb shell dumpsys input_method | grep -q "mInputShown=true" && adb shell input keyevent 4
  python3 "$here/tap.py" "=Открыть" || fail "No open button on the debug screen"
}
# Opens <magnet>, taps the track named <track> in its list and waits until it plays: the play button, on the
# player bar under the list, is described as "Пауза" only once the player has data and plays.
play_track() {
  open_magnet "$1"
  for _ in $(seq 10); do
    sleep 3
    python3 "$here/tap.py" "$2" && break
  done || fail "No track $2 on the album screen"
  for _ in $(seq "$3"); do
    sleep 3
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null && adb shell cat /sdcard/ui.xml | grep -q 'content-desc="Пауза"' && break
  done || fail "The track does not start playing"
}

# Waits until a track of <length> (m:ss) plays, or fails with <message>. The progress bar of the player bar, and
# the seek bar of the full player, are described as "played / length".
await_length() {
  for _ in $(seq 20); do
    sleep 3
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml | grep -q "content-desc=\"[0-9:]* / $1\"" &&
      adb shell cat /sdcard/ui.xml | grep -q 'content-desc="Пауза"' && return 0
  done
  fail "$2"
}
# Taps the track named <track> in the open album and waits until a track of <length> (m:ss) plays.
switch_track() {
  python3 "$here/tap.py" "$1" || fail "No track $1 on the album screen"
  await_length "$2" "Track $1 does not start playing after another track"
}
# Waits up to $2 s until the element described as $1 shows; returns 1 when it does not.
await_desc() {
  for _ in $(seq "$2"); do
    sleep 1
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml | grep -qF "content-desc=\"$1" && return 0
  done
  return 1
}

here="$(dirname "$0")"
# Waits up to $2 s for an element with text $1 on screen.
await_text() {
  for _ in $(seq "$2"); do
    sleep 1
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml | grep -qF "text=\"$1" && return 0
  done
  return 1
}
# ilia, 2026-11-30: a vibe track from Soulseek showed no artist. Every path to sound checks that the track playing
# names its artist $1 on screen and in the media session (the system's card, the car), and its album $2 there.
# Step $3 names the path in the failure.
check_metadata() {
  shown=
  # As the screen dump writes it.
  xml="$(printf '%s' "$1" | sed 's/&/\&amp;/g; s/</\&lt;/g; s/>/\&gt;/g; s/"/\&quot;/g')"
  for _ in $(seq 15); do
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml | grep -qF "text=\"$xml\"" && shown=yes && break
    sleep 1
  done
  [ -n "$shown" ] || fail "$3: the player does not name the artist «$1»"
  card="$(adb shell dumpsys media_session | grep -o 'description=.*' | grep -v '^description=null' | head -1)"
  # API 27 prints no description: the screen's check stands alone there.
  echo "$3 media card: ${card:-none}"
  [ -z "$card" ] || echo "$card" | grep -qiF "$1" || fail "$3: the media session names no artist «$1»"
  [ -z "$card" ] || [ -z "$2" ] || echo "$card" | grep -qiF "$2" || fail "$3: the media session names no album «$2»"
}
# The first launch asks for the user's taste: pick an artist found by name, and the search tab then recommends
# artists like it, new releases above and albums not heard yet under them; the next launch shows them at once from the device.
echo "::group::Taste poll and recommendations"
adb shell am force-stop "$package"
launched=$(date +%s)
adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1
await_text "Кого вы слушаете" 20 || fail "No taste poll on the first launch"
metric() {
  echo "METRIC $1=$(($(date +%s) - $2))" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
}
metric launch_to_poll_s "$launched"
python3 "$here/tap.py" "Найти исполнителя" || fail "No artist search in the poll"
# Typed at once, the first letter was lost to the keyboard still opening on API 37.0.
sleep 1
adb shell input text "Pink%sFloyd"
typed=$(date +%s)
adb shell dumpsys input_method | grep -q "mInputShown=true" && adb shell input keyevent 4
# The search field may hold the same text, so the artist is the last element with it.
for _ in $(seq 30); do
  sleep 1
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  found=$(adb shell cat /sdcard/ui.xml | grep -o 'text="Pink Floyd"' | wc -l)
  in_field=$(adb shell cat /sdcard/ui.xml | grep -o 'text="Pink Floyd"[^>]*class="android.widget.EditText"' | wc -l)
  [ "$found" -gt "$in_field" ] && python3 "$here/tap.py" "=Pink Floyd" $((found - 1)) > /dev/null && break
done || fail "The poll's search does not find Pink Floyd"
metric poll_search_to_artist_s "$typed"
python3 "$here/tap.py" "Готово (1)" || fail "Picking Pink Floyd did not count on the done button"
done_at=$(date +%s)
# Then the first launch asks for a Soulseek login: skipped here, entered in the Soulseek step below.
await_text "Вход в Soulseek" 10 || fail "No Soulseek login after the taste poll"
python3 "$here/tap.py" "Пропустить" || fail "No skip button on the Soulseek login"
# The app opens on "Мой вайб"; the recommendations are on the search tab.
for _ in $(seq 10); do python3 "$here/tap.py" "Поиск" > /dev/null && break; sleep 1; done || fail "No search tab after the poll"
await_text "Для вас" 30 || fail "No recommendations for the picked artist"
metric poll_to_recommendations_s "$done_at"
# New releases need one in the last year by Pink Floyd or an artist like them: not always there, so not a failure.
if await_text "Новые релизы для вас" 20; then
  metric poll_to_new_releases_s "$done_at"
else
  echo "::warning::No new releases for Pink Floyd and similar artists"
fi
adb exec-out screencap -p > screen-recommendations.png
# Albums of the recommended artists, under them: on a short screen small swipes bring the header in (half a screen
# went past it on API 35).
await_unheard() {
  size=$(adb shell wm size | grep -o '[0-9]*x[0-9]*' | tail -1)
  x=$((${size%x*} / 2)) h=${size#*x}
  for i in $(seq "$1"); do
    await_text "Вы ещё не слушали" 1 && return 0
    [ $((i % 3)) -eq 0 ] && adb shell input swipe "$x" $((h * 2 / 3)) "$x" $((h / 2)) 500
  done
  return 1
}
await_unheard 30 || fail "No albums of the recommended artists the user has not heard"
metric poll_to_unheard_s "$done_at"
adb shell am force-stop "$package"
launched=$(date +%s)
adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1
await_desc "Слушать" 20 || fail "The app did not open on its vibe tab"
python3 "$here/tap.py" "Поиск" > /dev/null || fail "No search tab"
await_text "Для вас" 20 || fail "The recommendations did not come back after a restart"
metric launch_to_recommendations_s "$launched"
await_unheard 10 || fail "The albums not heard yet did not come back after a restart"
metric launch_to_unheard_s "$launched"
echo "::endgroup::"
echo "::group::Play a track from a local seeder"
work="$(mktemp -d)"
hash="$(python3 "$here/make-test-torrent.py" "$work")"
# A second album, for the library tab's queue across albums below; short tracks, so it downloads whole in seconds.
hash2="$(python3 "$here/make-test-torrent.py" "$work/second" "Второй альбом" "01 Гром.wav=20" "02 Град.wav=25")"
python3 "$here/seed.py" "$work/$hash.torrent" "$work/data" "$work/second/$hash2.torrent" "$work/second/data" \
  > seeder.log 2>&1 &
seeder=$!
# adb carries the peer connection; the emulator's NAT left dead connections open on the host side.
adb reverse tcp:6882 tcp:6882
trap 'kill %1 2>/dev/null; tail -5 seeder.log' EXIT
play_track "magnet:?xt=urn:btih:$hash&x.pe=127.0.0.1:6882" "Тишина" 10
adb exec-out screencap -p > screen-playing.png
# Then the next tracks: each has its own length, so the position line shows which one plays. The first track
# downloads in 15 s at the seeder's rate; once it is complete the torrent counts as finished, as with a short
# track on a phone, and seeds drop a finished peer.
sleep 30
switch_track "Ветер" "1:30"
switch_track "Дождь" "2:00"
adb exec-out screencap -p > screen-third.png
# The album with its third track highlighted as playing, in the log too.
if command -v convert > /dev/null; then
  echo "SCREEN third.jpg base64: $(convert screen-third.png -resize 360x -quality 70 jpg:- | base64 -w0)"
fi
# Pause and play from the bar under the album, then the full player from the bar: previous and next track,
# and back to the album. The torrent is on disk by now, so the next track's time is the app's own.
python3 "$here/tap.py" "Пауза" || fail "No pause button on the player bar"
await_desc "Играть" 10 || fail "The bar's pause button did not pause"
python3 "$here/tap.py" "Играть" || fail "No play button on the player bar"
await_desc "Пауза" 20 || fail "The bar's play button did not play again"
python3 "$here/tap.py" "Открыть плеер" || fail "No player bar over the album"
await_desc "Свернуть плеер" 10 || fail "A tap on the player bar did not open the player"
adb shell cat /sdcard/ui.xml | grep -q 'text="Альбом «' || fail "The player names no album"
adb exec-out screencap -p > screen-player.png
# The seek bar draws the playing track's waveform from its file on disk; the log says how long the decode took.
for _ in $(seq 20); do
  sleep 1
  adb shell logcat -d -s peerlude:I | grep -q "waveform «03 Дождь" && break
done || fail "The player drew no waveform for the playing track"
decode_ms="$(adb shell logcat -d -s peerlude:I | grep -o "waveform «03 Дождь[^»]*»: [0-9]* ms" | tail -1 | grep -oE "[0-9]+ ms" | cut -d" " -f1)"
echo "METRIC waveform_decode_ms=$decode_ms" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
adb exec-out screencap -p > screen-waveform.png
# Artifacts are out of reach for some reviewers; the log carries a small copy.
echo "SCREEN waveform.jpg base64: $(convert screen-waveform.png -resize 540x -quality 75 jpg:- | base64 -w0)"
# Share hands the release's magnet to the system: its share sheet, or straight to the only app that takes text
# (Messaging on the emulator). Back returns to the player.
python3 "$here/tap.py" "Поделиться" || fail "No share button in the player"
for _ in $(seq 20); do
  sleep 1
  adb shell dumpsys window | grep "mCurrentFocus" | grep -v "$package" | grep -q "Window{" && break
done || {
  adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp"
  fail "The share button did not open the share sheet"
}
adb exec-out screencap -p > screen-share.png
adb shell logcat -d -s peerlude:I | grep -q "share: magnet:?xt=urn:btih:$hash" || fail "Share did not send the release's magnet"
adb shell input keyevent 4
await_desc "Свернуть плеер" 10 || {
  adb shell input keyevent 4
  await_desc "Свернуть плеер" 10
} || fail "Back from the share sheet did not return to the player"
python3 "$here/tap.py" "Предыдущий трек" || fail "No previous button in the player"
await_length "1:30" "The previous track does not play from the player"
python3 "$here/tap.py" "Следующий трек" || fail "No next button in the player"
next_tapped=$(date +%s)
await_length "2:00" "The next track does not play from the player"
echo "METRIC next_track_to_sound_s=$(($(date +%s) - next_tapped))" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# The album's name on top closes the player into the album's tracks.
python3 "$here/tap.py" "Альбом «" || fail "No album name on top of the player"
await_desc "Трек " 10 || fail "A tap on the album name did not open the album"
await_desc "Свернуть плеер" 1 && fail "The album name left the player open"
echo "::endgroup::"

echo "::group::Open a shared link"
# The magnet the share button sends, for track 2 (file 1) of the local seeder's album, tapped in another app. The
# app is closed first, as on the phone of whoever gets it; the album is on disk by now, so the time is the app's own.
adb shell am force-stop "$package"
link="magnet:?xt=urn:btih:$hash&x.pe=127.0.0.1:6882&so=1"
link_opened=$(date +%s)
# Quoted for the device's shell; the package is named so that no torrent client of the image takes it.
adb shell "am start -a android.intent.action.VIEW -p $package -d '$link'"
await_length "1:30" "A shared link does not play its track"
echo "METRIC shared_link_to_sound_s=$(($(date +%s) - link_opened))" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
adb shell cat /sdcard/ui.xml | grep -q 'content-desc="Трек 2. ' || fail "A shared link did not show its album's tracks"
# The same magnet pasted into the search, for track 3 (file 2): it opens the album and plays that track.
python3 "$here/tap.py" "Поиск" || fail "No search tab"
python3 "$here/tap.py" "Строка поиска" || fail "No search field"
sleep 2
adb shell "input text 'magnet:?xt=urn:btih:$hash&x.pe=127.0.0.1:6882&so=2'"
python3 "$here/tap.py" "Найти" || fail "No search button"
pasted=$(date +%s)
await_length "2:00" "A magnet pasted into the search does not play its track"
echo "METRIC pasted_magnet_to_sound_s=$(($(date +%s) - pasted))" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
echo "::endgroup::"

echo "::group::Download a second album whole"
# Both tracks played, so both are whole on the device for «На устройстве».
play_track "magnet:?xt=urn:btih:$hash2&x.pe=127.0.0.1:6882" "Гром" 10
sleep 10
switch_track "Град" "0:25"
sleep 10
echo "::endgroup::"

echo "::group::Play a track from the tracks on the device"
# The seeder stops, so no byte can come from a peer: the tracks downloaded whole above must show in the library
# after a restart, filter as the user types, and play from the disk.
kill "$seeder" 2>/dev/null
adb shell am force-stop "$package"
adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1
for _ in $(seq 20); do
  python3 "$here/tap.py" "Библиотека" > /dev/null && break
  sleep 1
done || fail "No library tab"
tap_chip "На устройстве" || fail "No chip for the tracks on the device"
for _ in $(seq 10); do
  sleep 1
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml | grep -q 'text="01 Гром"' && break
done || fail "The tracks on the device do not list a track downloaded whole"
# A slow emulator drops keys typed before the field has focus (API 37.0): tap and type again until it shows.
for _ in 1 2 3; do
  python3 "$here/tap.py" "Поиск в библиотеке" || fail "No library search field"
  sleep 2
  adb shell input text "02"
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml | grep -q 'text="02"' && break
done
adb shell dumpsys input_method | grep -q "mInputShown=true" && adb shell input keyevent 4
# «01 Гром»: among the four rows a short screen shows, and not on the player bar, which names «02 Град», played
# last. Polled: the 16 KB-page emulator filters slower than 2 s.
filtered=
for _ in $(seq 10); do
  sleep 1
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml | grep -q 'text="01 Гром"' || { filtered=1; break; }
done
[ -n "$filtered" ] || fail "Typing in the search did not filter the tracks"
adb exec-out screencap -p > screen-cached.png
cached_tapped=$(date +%s)
python3 "$here/tap.py" "02 Ветер" || fail "Typing in the search hid the track it names"
await_length "1:30" "A track on the device does not play offline"
echo "METRIC cached_track_tap_to_sound_s=$(($(date +%s) - cached_tapped))" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# ilia, 2026-12-02: a track started from a library tab plays in the queue of the whole tab, not of its album. "02"
# keeps «02 Ветер» and «02 Град» of the other album: previous or next (whichever is not past the end) plays that one.
python3 "$here/tap.py" "Открыть плеер" || fail "No player bar over the tracks on the device"
await_desc "Свернуть плеер" 10 || fail "A tap on the player bar did not open the player"
adb shell cat /sdcard/ui.xml | grep -q 'text="Библиотека · На устройстве"' ||
  fail "The player does not name the library tab it plays from"
other=
for button in "Следующий трек" "Предыдущий трек"; do
  tab_switched=$(date +%s)
  python3 "$here/tap.py" "=$button" || fail "No button «$button» in the player"
  for _ in $(seq 10); do
    sleep 1
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml | grep -q 'content-desc="[0-9:]* / 0:25"' && other=$button && break 2
  done
done
[ -n "$other" ] || fail "Next and previous do not leave the album in the queue of «На устройстве»"
await_length "0:25" "The other album's track in the tab's queue does not play"
metric tab_queue_next_to_sound_s "$tab_switched"
# Shuffle over the tab: the track playing comes first, so next plays the other album's track again.
python3 "$here/tap.py" "Перемешивание выключено" || fail "No shuffle button in the player"
await_desc "Перемешивание включено" 5 || fail "The shuffle button did not turn shuffle on"
shuffled=$(date +%s)
python3 "$here/tap.py" "=Следующий трек" || fail "No next button in the player"
await_length "1:30" "Next with shuffle on does not play another album's track of «На устройстве»"
metric tab_shuffle_next_to_sound_s "$shuffled"
python3 "$here/tap.py" "Перемешивание включено" || fail "No shuffle button in the player"
python3 "$here/tap.py" "Свернуть плеер" || fail "No collapse button in the player"
# A 320 dp wide screen, the narrowest phones and head units: the chips stay on one line each.
width="$(adb shell wm size | grep -oE '[0-9]+x' | tail -1 | tr -d x)"
adb shell wm density $((width / 2))
sleep 3
python3 "$here/tap.py" "Библиотека" > /dev/null
sleep 1
narrow_ok=yes
python3 "$here/one-line.py" "Альбомы" "Исполнители" "Треки" || narrow_ok=
adb exec-out screencap -p > screen-narrow.png
adb shell wm density reset
sleep 3
[ -n "$narrow_ok" ] || fail "On a 320 dp screen the library chips wrap their labels"
echo "::endgroup::"

# Ubuntu's swarm: thousands of real peers from the internet, legal. The magnet carries no metadata, so the
# file list (an ISO, no audio) appears only after peers sent it; then the stats line counts the peers.
# A free music torrent with real peers was not found: archive.org albums have only web seeds.
echo "::group::Fetch metadata from a live swarm"
page=https://releases.ubuntu.com/26.04/
name="$(curl -sSfL --retry 3 "$page" | grep -o 'ubuntu-[0-9.]*-desktop-amd64\.iso\.torrent' | sort -V | tail -1)"
curl -sSfL --retry 3 -o "$work/live.torrent" "$page$name"
live_hash="$(python3 -c 'import sys, libtorrent as lt; print(lt.torrent_info(sys.argv[1]).info_hash())' "$work/live.torrent")"
echo "Torrent $name $live_hash"
open_magnet "magnet:?xt=urn:btih:$live_hash&tr=https%3A%2F%2Ftorrent.ubuntu.com%2Fannounce"
# The stats line is on the debug screen, under the opened album.
sleep 1
adb shell input keyevent 4
for _ in $(seq 30); do
  sleep 3
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  stats="$(adb shell cat /sdcard/ui.xml | grep -o 'text="Старт[^"]*"')"
  peers="$(echo "$stats" | grep -o 'Пиры: [0-9]*' | grep -o '[0-9]*')"
  adb shell cat /sdcard/ui.xml | grep -q 'text="В раздаче нет аудиофайлов"' && [ "${peers:-0}" -ge 5 ] && break
done || fail "No metadata or fewer than 5 peers from the live swarm"
echo "$stats"
adb exec-out screencap -p > screen-live.png
echo "::endgroup::"
# The user's path on the real sites: find an album in the catalog, tap it, and the app picks a release on
# the trackers and plays it. Downloads part of a commercial album, which ilia allowed on 2026-11-27.
echo "::group::Find an album and play it"
adb shell am force-stop "$package"
adb logcat -c
# Seconds since $2 for the step $1 of the user's path, into the job summary. Rough: a screen dump takes seconds.
metric() {
  echo "METRIC $1=$(($(date +%s) - $2))" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
}
# Waits up to $1 s for the tapped album's track list in the player; returns 1 on an error or the wait running out.
await_tracks() {
  for _ in $(seq "$1"); do
    sleep 1
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml > ui.xml
    grep -qE 'content-desc="Трек [0-9]+\. ' ui.xml && return 0
    grep -q 'text="Ошибка: ' ui.xml && return 1
  done
  return 1
}
# The description of the album's first track that plays ("Трек N. title"): a catalog track the release lacks is
# greyed out above it, described as "Трек N не найден в раздаче: title".
first_track() {
  grep -oE 'content-desc="Трек [0-9]+\. [^"]*"' ui.xml | head -1 | sed 's/^content-desc="//; s/"$//'
}
# Nothing of the tapped album plays until one of its tracks is tapped. $1 says whether a track played before the
# album tap ("playing") or not ("silent"); that one must play on while the album opens.
check_no_autoplay() {
  title="$(first_track | sed -E 's/^Трек [0-9]+\. //')"
  sleep 5
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml > ui.xml
  # The playing title shows on the player bar under the list, so a title twice on screen is the one that plays.
  [ "$(grep -oF "text=\"$title\"" ui.xml | wc -l)" -lt 2 ] || fail "The album started playing without a track tap"
  if [ "$1" = playing ]; then
    # A slow swarm can stall that track ("Загружаю трек…"); stalled is still playing, stopped is not.
    grep -qE 'content-desc="Пауза"|text="Загружаю трек' ui.xml || fail "The album tap stopped the track that played"
  else
    grep -q 'content-desc="Пауза"' ui.xml && fail "Something plays before a track was tapped"
  fi
}
# Taps the opened album's first track and waits up to $1 s until that track plays, setting $track_tapped.
play_first_track() {
  title="$(first_track | sed -E 's/^Трек [0-9]+\. //')"
  python3 "$here/tap.py" "$(first_track)" > /dev/null || return 1
  track_tapped=$(date +%s)
  for _ in $(seq "$1"); do
    sleep 1
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml > ui.xml
    grep -q 'content-desc="Пауза"' ui.xml && [ "$(grep -oF "text=\"$title\"" ui.xml | wc -l)" -ge 2 ] && return 0
  done
  return 1
}
launched=$(date +%s)
adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1
for _ in $(seq 20); do
  python3 "$here/tap.py" "Поиск" && break
  sleep 1
done || fail "No search tab"
metric launch_to_ui_s "$launched"
python3 "$here/tap.py" "Строка поиска" || fail "No search field"
adb shell input text "Pink%sFloyd%sThe%sDark%sSide%sof%sthe%sMoon"
python3 "$here/tap.py" "Найти" || fail "No search button"
searched=$(date +%s)
for i in $(seq 60); do
  sleep 1
  # MusicBrainz answers 503 for minutes to the runners' shared addresses: search again, as a user would.
  [ $((i % 15)) -eq 0 ] && python3 "$here/tap.py" "Найти" > /dev/null
  # The row's "artist · year" line: the catalog also lists tributes named after the album.
  python3 "$here/tap.py" "Pink Floyd · 1973" && break
done || fail "The catalog shows no Pink Floyd album of 1973"
metric search_to_albums_s "$searched"
tapped=$(date +%s)
playing=
# The catalog's track list shows before a release is found: its first row, playable, still searched or missing.
await_desc "Трек 1" 30 && metric album_tap_to_list_s "$tapped"
if await_tracks 90; then
  metric album_tap_to_tracks_s "$tapped"
  check_no_autoplay silent
  play_first_track 60 && playing=yes
fi
if [ -z "$playing" ]; then
  adb exec-out screencap -p > screen-album.png
  echo "Texts on the player:"; adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | head -60
  python3 "$here/tap.py" "Поиск"; sleep 2; adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  fail "The album found in the catalog does not play"
fi
metric track_tap_to_sound_s "$track_tapped"
metric album_tap_to_sound_s "$tapped"
metric launch_to_sound_s "$launched"
check_metadata "Pink Floyd" "Dark Side" "Catalog album"
# How many of the catalog's tracks the opened release matched, and how long matching took.
match="$(adb logcat -d -s peerlude:I | grep -oE 'match .*: [0-9]+/[0-9]+ in [0-9]+ ms' | tail -1)"
echo "$match"
if [ -n "$match" ]; then
  echo "METRIC album_tracks_matched=$(echo "$match" | sed -E 's|.*: ([0-9]+)/.*|\1|')" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
  echo "METRIC album_tracks_total=$(echo "$match" | sed -E 's|.*/([0-9]+) in.*|\1|')" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
  echo "METRIC track_match_ms=$(echo "$match" | sed -E 's|.* in ([0-9]+) ms|\1|')" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
fi
adb exec-out screencap -p > screen-album.png
# ilia, 2026-11-29: a tap on the system's media card (the notification shade) opens the app on the full player.
# The card shows the session's title: "description=<title>, <artist>, <album>" (the bar merges its texts away).
title="$(adb shell dumpsys media_session | grep -o 'description=[^,]*' | sed 's/^description=//' | grep -vx null | head -1)"
# API 27 prints no description there: our media notification's title then, not the system's ones above it.
[ -n "$title" ] || title="$(adb shell dumpsys notification --noredact |
  awk -v pkg="pkg=$package" 'index($0, "NotificationRecord") { ours = index($0, pkg) > 0 } ours && /android.title=/' |
  grep -o 'android.title=String ([^)]*' | sed 's/^.*(//' | head -1)"
[ -n "$title" ] || {
  adb shell dumpsys media_session | grep -iE 'metadata|description' | head -10
  fail "No track title in the media session"
}
echo "Media card title: $title"
adb shell cmd statusbar expand-notifications
sleep 2
adb shell uiautomator dump /sdcard/ui.xml > /dev/null
adb shell cat /sdcard/ui.xml | grep -o "<node [^>]*text=\"$title[^>]*" | grep -oE '(package|bounds)="[^"]*"' | tr '\n' ' ' || true; echo
python3 "$here/tap.py" "$title" || {
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | head -40
  adb shell cmd statusbar collapse
  fail "No media card for «$title» in the notification shade"
}
carded=$(date +%s)
await_desc "Свернуть плеер" 10 || {
  adb exec-out screencap -p > screen-media-card.png
  adb shell dumpsys activity activities | grep -E 'mResumedActivity|mFocusedActivity' | head -3
  adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | head -30
  fail "A tap on the media card did not open the full player"
}
metric media_card_to_player_s "$carded"
python3 "$here/tap.py" "Свернуть плеер" || fail "No collapse button in the player"
await_desc "Открыть плеер" 10 || fail "Collapsing the player did not return to the album"
# The heart on the player bar likes the track that plays; the full player shows the same like. The track stays liked
# for the library's «Треки» below.
await_desc "В любимые треки: Pink Floyd — " 10 || {
  adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | head -40
  fail "No heart for the playing track on the player bar"
}
like="$(adb shell cat /sdcard/ui.xml | grep -o 'content-desc="В любимые треки: Pink Floyd — [^"]*"' | head -1 | sed 's/^content-desc="//; s/"$//')"
liked_track="${like#В любимые треки: }"
liked_title="${liked_track#Pink Floyd — }"
python3 "$here/tap.py" "$like" || fail "No heart on the player bar"
await_desc "Убрать из любимых треков: $liked_track" 5 || fail "The bar's heart did not like the playing track"
python3 "$here/tap.py" "Открыть плеер" || fail "No player bar over the album"
await_desc "Свернуть плеер" 10 || fail "A tap on the player bar did not open the player"
adb shell cat /sdcard/ui.xml | grep -qF "content-desc=\"Убрать из любимых треков: $liked_track" ||
  fail "The full player does not show the track liked from the bar"
# Lyrics: the toggle under the buttons swaps the cover for the playing track's lyrics, fetched from lrclib.net as
# the player opened; until they come (or when there are none) the button is greyed out.
lyrics_tapped=$(date +%s)
for _ in $(seq 20); do
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml | grep -q 'content-desc="Текст"[^>]*enabled="true"' && break
  sleep 1
done
python3 "$here/tap.py" "=Текст" || fail "No lyrics button in the player"
await_desc "Обложка" 5 || fail "The lyrics button did not show the lyrics (greyed out: none found in 20 s?)"
metric lyrics_tap_to_text_s "$lyrics_tapped"
adb logcat -d -s peerlude | grep "lyrics «" | tail -3
echo "METRIC lyrics_lines=$(adb logcat -d -s peerlude | grep -o 'lyrics «.*»: [0-9]*' | tail -1 | grep -oE '[0-9]+$' || echo 0)" |
  tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
adb exec-out screencap -p > screen-lyrics.png
# Karaoke: the model downloads once (MDX-Net 53 MB here, the 64-bit one), then the vocals are removed on the device ahead of playback.
# ffprobe checks the karaoke video for the TV below.
command -v ffprobe > /dev/null || { sudo apt-get update -qq && sudo apt-get install -y -qq ffmpeg; } > /dev/null
# A Cast receiver's player for the same video: Shaka Player in Chrome (the runner's), from another origin.
receiver_modules=$(mktemp -d)
npm install -s --no-audit --no-fund --prefix "$receiver_modules" playwright-core@1.56.1 shaka-player@4.16.0 \
  mux.js@7.1.0 > /dev/null || fail "Could not install the Cast receiver's player"
# Repeat one track: a track change turns karaoke off, and a short track can end while the model downloads.
python3 "$here/tap.py" "=Повтор выключен" || fail "No repeat button in the player"
python3 "$here/tap.py" "=Повтор очереди" || fail "The repeat button did not switch to the queue"
await_desc "Повтор трека" 5 || fail "The repeat button did not switch to one track"
karaoke_tapped=$(date +%s)
python3 "$here/tap.py" "=Караоке" || fail "No karaoke button in the player"
await_desc "Громкость голоса: 0 %" 5 || fail "Karaoke shows no voice slider"
for _ in $(seq 240); do
  sleep 1
  adb logcat -d -s peerlude | grep -q "karaoke: sound .* after the switch" && break
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml | grep -o 'text="Караоке не включилось[^"]*"' && fail "Karaoke failed"
done
adb logcat -d -s peerlude | grep "karaoke" | tail -8
adb logcat -d -s peerlude | grep -q "karaoke: sound .* after the switch" || fail "Karaoke gave no sound in 4 minutes"
metric karaoke_tap_to_sound_s "$karaoke_tapped"
echo "METRIC karaoke_on_to_sound_s=$(adb logcat -d -s peerlude | grep -oE 'karaoke: sound [0-9]+ ms after the switch' |
  tail -1 | grep -oE '[0-9]+' | awk '{ printf "%.1f", $1 / 1000 }')" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# The karaoke for a TV: live video (lyrics + the mix) the phone encodes, as a DLNA TV and Chromecast would fetch it.
# Fetched right as the karaoke sounds, while the first chunks play even if the live swarm lags.
video_url=$(adb logcat -d -s peerlude | grep -oE 'karaoke video: http://127.0.0.1:[0-9]+/karaoke-[^ ]+\.ts' | tail -1 |
  sed 's/^karaoke video: //')
[ -n "$video_url" ] || fail "No karaoke video address in the log"
video_port=$(echo "$video_url" | sed -E 's|http://127.0.0.1:([0-9]+)/.*|\1|')
adb forward tcp:18080 "tcp:$video_port"
local_url=$(echo "$video_url" | sed "s|127.0.0.1:$video_port|127.0.0.1:18080|")
curl -s --max-time 20 -o karaoke.ts -w '%{time_starttransfer}\n' "$local_url" > video-ttfb.txt || true
echo "METRIC karaoke_video_first_byte_s=$(cat video-ttfb.txt)" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
curl -s --max-time 5 "${local_url%.ts}.m3u8" | tee karaoke.m3u8 | head -8
grep -q '#EXTINF' karaoke.m3u8 || fail "The karaoke HLS playlist lists no segments"
# A real TV failed here while curl passed (ilia, 2026-11-30): the receiver must play it under browser rules.
MODULES="$receiver_modules/node_modules" node "$here/cast-receiver.js" "${local_url%.ts}.m3u8" | tee receiver.txt
grep -q '^Cast receiver: played' receiver.txt || fail "A Cast receiver's player cannot play the karaoke video"
grep '^METRIC' receiver.txt >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
# A TV that plays 12 s behind the live edge must not run out of the segments the phone keeps.
MODULES="$receiver_modules/node_modules" node "$here/cast-receiver.js" "${local_url%.ts}.m3u8" 12 | tee receiver-far.txt
grep '^METRIC' receiver-far.txt >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
grep -q '^Cast receiver: played' receiver-far.txt || fail "A Cast receiver 12 s behind the live edge cannot play the karaoke video"
ffprobe -v error -show_entries stream=codec_name,width,height,nb_read_frames -count_frames karaoke.ts | tee video-probe.txt
grep -q 'codec_name=h264' video-probe.txt && grep -q 'codec_name=aac' video-probe.txt ||
  fail "The karaoke video has no H.264 and AAC streams"
frames=$(grep -A3 'codec_name=h264' video-probe.txt | grep -oE 'nb_read_frames=[0-9]+' | grep -oE '[0-9]+')
seconds=$(ffprobe -v error -show_entries format=duration -of csv=p=0 karaoke.ts)
echo "METRIC karaoke_video_fps=$(awk -v f="$frames" -v s="$seconds" 'BEGIN { if (s > 0) printf "%.1f", f / s }')" |
  tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
ffmpeg -v error -ss 8 -i karaoke.ts -frames:v 1 screen-karaoke-video.png -y || true
adb logcat -d -s peerlude | grep "karaoke video" | tail -4
echo "METRIC karaoke_video_cpu_pct=$(adb logcat -d -s peerlude | grep -oE 'encoder thread cpu [0-9]+' | tail -1 |
  grep -oE '[0-9]+$' || echo none)" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# The model must keep ahead of playback: the median real-time factor of its chunks so far, under 1.
rtf=$(adb logcat -d -s peerlude | grep -oE 'karaoke chunk: .* rtf [0-9.]+' | grep -oE '[0-9.]+$' | sort -n |
  awk '{ a[NR] = $1 } END { if (NR) print a[int((NR + 1) / 2)] }')
echo "METRIC karaoke_rtf=${rtf:-none}" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# MDX-Net's test chunk on silence; over 0.8 the device switches to Spleeter, as the emulator does.
echo "METRIC karaoke_mdx_test_rtf=$(adb logcat -d -s peerlude | grep -oE 'test chunk rtf [0-9.]+' | tail -1 |
  grep -oE '[0-9.]+$' || echo none)" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
await_desc "Пауза" 5 || fail "Karaoke stopped the playback"
adb exec-out screencap -p > screen-karaoke.png
python3 "$here/tap.py" "=Оригинал" || fail "No button to turn karaoke off"
await_desc "Пауза" 10 || fail "Turning karaoke off stopped the playback"
# Another track plays with the voice (ilia, 2026-11-30): karaoke on, next track, the button is "Караоке" again.
python3 "$here/tap.py" "=Караоке" || fail "No karaoke button to turn it on again"
python3 "$here/tap.py" "Следующий трек" || fail "No next button in the player"
await_desc "Караоке" 5 || fail "Karaoke stayed on after the track changed"
python3 "$here/tap.py" "Предыдущий трек" || fail "No previous button in the player"
await_desc "Пауза" 30 || fail "The previous track did not play again"
python3 "$here/tap.py" "=Повтор трека" || fail "No repeat button to turn repeat off"
# The corner button opens the lyrics on the whole screen, with the player bar; its own button closes them.
python3 "$here/tap.py" "Развернуть текст" || fail "No button that opens the lyrics on the whole screen"
await_desc "Свернуть текст" 5 || fail "The lyrics did not open on the whole screen"
adb exec-out screencap -p > screen-lyrics-full.png
python3 "$here/tap.py" "Свернуть текст" || fail "No button that closes the whole-screen lyrics"
await_desc "Развернуть текст" 5 || fail "Closing the whole-screen lyrics did not return to the player"
python3 "$here/tap.py" "=Обложка" || fail "No cover button over the lyrics"
python3 "$here/tap.py" "Свернуть плеер" || fail "No collapse button in the player"
await_desc "Трек " 10 || fail "Collapsing the player did not return to the album"
# The artist under the track in the player opens the artist's page (ilia, 2026-11-29); the page replaces the
# player, so back returns to the album.
python3 "$here/tap.py" "Открыть плеер" || fail "No player bar over the album"
await_desc "Свернуть плеер" 10 || fail "A tap on the player bar did not open the player"
python3 "$here/tap.py" "=Pink Floyd" || fail "No artist under the track in the player"
for _ in $(seq 30); do
  sleep 1
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml | grep -q 'content-desc="В любимые исполнители: Pink Floyd' &&
    [ "$(adb shell cat /sdcard/ui.xml | grep -oE 'альбом(ы|ов): Pink Floyd — ' | wc -l)" -ge 2 ] && break
done || {
  adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | head -30
  fail "A tap on the artist in the player does not open the artist's page"
}
adb exec-out screencap -p > screen-artist.png
adb shell input keyevent 4
await_desc "Трек " 10 || fail "Back from the artist's page did not return to the album"
adb shell cat /sdcard/ui.xml > ui.xml
# Taps release $1 in the open source menu and waits until it sounds (returns 0) or says why not (returns 1),
# setting $switched and $last_sound. The track before must play on meanwhile: half a minute of silence fails,
# or with $2 = soft only warns (live Soulseek users can stop sending mid-switch, which no app can prevent).
switch_source() {
  # Soulseek folders often share a title ("The Dark Side of the Moon"): tap the one not playing now, as
  # menu_source picked it. The first match could be the current one, disabled, which leaves the menu open.
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml > ui.xml
  python3 "$here/tap.py" "=$1" "$(menu_index "$1")" || fail "No release $1 in the source menu"
  switched=$(date +%s)
  last_sound=$switched
  replaced=
  for _ in $(seq 75); do
    sleep 1
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml > ui.xml
    grep -q 'text="Ошибка: ' ui.xml && break
    if ! grep -q 'content-desc="Пауза"' ui.xml; then
      # Swapping tracks takes a moment, and so may the old release's next track on the emulator's slow link.
      [ $(($(date +%s) - last_sound)) -le 30 ] || {
        grep -oE '(text|content-desc)="[^"]+"' ui.xml | head -40
        [ "$2" = soft ] && { echo "::warning::The sound stopped while switching to $1"; return 1; }
        fail "The sound stopped while switching to another release"
      }
      continue
    fi
    # The button names the new release once it holds the album and sent the track, and the loading line goes
    # when its track replaced the one before: from then on "Пауза" is the new release's sound.
    if ! grep -q 'text="Ищу пиров' ui.xml && python3 -c 'import sys, xml.etree.ElementTree as ET; sys.exit(all(n.get("text") != "Источник: " + sys.argv[2] for n in ET.parse(sys.argv[1]).iter("node")))' ui.xml "$1"; then
      # The first sight of the new release can still show the old track's last frame: look once more.
      [ -n "$replaced" ] && return 0
      replaced=yes
      continue
    fi
    last_sound=$(date +%s)
  done
  grep -oE 'text="Ошибка[^"]*"' ui.xml || true
  # The old release must still play after a source that failed; a slow swarm may have it waiting for data.
  grep -qE 'content-desc="Пауза"|text="Загружаю трек' ui.xml || [ "$2" = soft ] ||
    fail "The old release stopped after another release failed"
  return 1
}
# The first source in the open menu (dumped to ui.xml) whose details hold <marker>, not playing now ("Сейчас · ...")
# and not among <tried>, one per line: the menu's title and details are two texts one after the other.
menu_source() {
  python3 - ui.xml "$1" "$2" <<'PY'
import sys, xml.etree.ElementTree as ET
texts = [n.get("text") for n in ET.parse(sys.argv[1]).iter("node") if n.get("text")]
tried = sys.argv[3].split("\n")
for title, details in zip(texts, texts[1:]):
    if sys.argv[2] in details and not details.startswith("Сейчас") and title not in tried:
        print(title)
        break
PY
}
# Which of the menu's sources titled <title> (from 0) is the first not playing now, for tap.py.
menu_index() {
  python3 - ui.xml "$1" <<'PY'
import sys, xml.etree.ElementTree as ET
texts = [n.get("text") for n in ET.parse(sys.argv[1]).iter("node") if n.get("text")]
same = [details for title, details in zip(texts, texts[1:]) if title == sys.argv[2]]
print(next((i for i, details in enumerate(same) if not details.startswith("Сейчас")), 0))
PY
}
# Then another release of the same album from the player's source menu, as a user whose release is slow or in
# the wrong format. A release that does not hold the album or send the track is an error the user sees while the
# old release plays on; the check then picks the next one, as a user would. A live swarm may have no other working
# release, which only warns. Then back to the first release, still in the session; a slow swarm there only warns.
first="$(adb shell cat /sdcard/ui.xml | grep -o 'text="Источник: [^"]*"' | head -1 | sed 's/^text="Источник: //; s/"$//')"
tried=
playing=
for attempt in 1 2 3; do
  python3 "$here/tap.py" "Источник: " || fail "No source menu in the player"
  other=
  for _ in $(seq 30); do
    sleep 1
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml > ui.xml
    other="$(menu_source " МБ · Сиды: " "$tried")"
    [ -n "$other" ] && break
  done
  [ -n "$other" ] || { grep -oE 'text="[^"]+"' ui.xml | head -30; break; }
  tried="$tried$other"$'\n'
  echo "Source $attempt: $other"
  switch_source "$other" && { playing=yes; break; }
done
echo "METRIC source_switch_attempts=$attempt" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
adb exec-out screencap -p > screen-source.png
[ -n "$first" ] || fail "The source button names no release"
if [ -n "$playing" ]; then
  metric source_switch_to_sound_s "$switched"
  metric source_switch_silence_s "$last_sound"
  echo "Back to: $first"
  python3 "$here/tap.py" "Источник: " || fail "No source menu in the player"
  sleep 2
  # The first release stays in the session, but a slow swarm may still not send the track's opening in time:
  # then the app keeps the second one playing, which switch_source checks.
  if switch_source "$first"; then
    metric source_return_to_sound_s "$switched"
  else
    echo "::warning::The first release did not send its track again in time; the second one played on"
  fi
else
  echo "::warning::No other release of the album sent its track; the first one played on"
fi
# The first album's cover on the player bar, to see the second one's replace it.
first_cover="$(python3 "$here/cover.py")" || fail "No cover on the player bar"
# Then another album of the same artist: the player must leave the first and play the second. On ilia's phone
# every album of an artist opened the same release on 2026-11-28. "Shine On You Crazy Diamond" opens the second.
python3 "$here/tap.py" "Поиск" || fail "No search tab"
# The albums alone: on top the band's own row would answer "=Pink Floyd" below.
python3 "$here/tap.py" "=Альбомы" || fail "No albums chip"
python3 "$here/tap.py" "Строка поиска" || fail "No search field"
# shellcheck disable=SC2046  # one key code per word: end of the line, then delete back and forward (the field keeps its text)
adb shell input keyevent 123 $(printf '67 112 %.0s' $(seq 60))
adb shell input text "Pink%sFloyd%sWish%sYou%sWere%sHere"
# No search key: the search runs as the typing pauses (ilia, 2026-11-29).
typed=$(date +%s)
counted=
# 75 s: with MusicBrainz down (2026-11-30) the catalog answers only after its timeout, about a minute.
for _ in $(seq 75); do
  sleep 1
  # Any release group by the band: the catalog lists several named like the album, and the 1975 one
  # can be below a small screen.
  # The rows of the first search stay until the answer comes: wait for a row titled as the second album.
  # Back hides the keyboard, which covers the rows below the first and would take a tap on one; with no
  # keyboard it would leave the search.
  adb shell dumpsys input_method | grep -q 'mInputShown=true' && adb shell input keyevent 4
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml > ui.xml
  grep -q 'text="Wish You Were Here"' ui.xml || continue
  [ -z "$counted" ] && metric typed_to_albums_s "$typed" && counted=yes
  # The band's row, by its title: a bare "=Pink Floyd" (Deezer and iTunes rows carry no year) also matched the
  # player bar's artist while other artists' rows came first, and opened the player instead of the album.
  row=$(python3 - ui.xml <<'PY'
import sys, xml.etree.ElementTree as ET
texts = [n.get("text") for n in ET.parse(sys.argv[1]).iter("node") if n.get("text")]
rows = [after for title, after in zip(texts, texts[1:]) if title == "Wish You Were Here"]
sys.exit(next((print(i) for i, after in enumerate(rows) if after == "Pink Floyd" or after.startswith("Pink Floyd · ")), 1))
PY
  ) && python3 "$here/tap.py" "=Wish You Were Here" "$row" && break
done || fail "The catalog shows no Pink Floyd album for Wish You Were Here"
# The loop ends quietly when no row came (its last command is the continue).
[ -n "$counted" ] || fail "The catalog shows no Wish You Were Here row in 75 s"
switched=$(date +%s)
# The first album plays on while the second opens and until a track of the second is tapped: the silence is
# the time from that tap, which stops the first album, to the second's sound.
playing=
if await_tracks 90; then
  grep -qi 'content-desc="Трек 1\. [^"]*Shine On' ui.xml || fail "The second album lists other tracks first"
  check_no_autoplay playing
  play_first_track 60 && playing=yes
fi
if [ -z "$playing" ]; then
  adb exec-out screencap -p > screen-second-album.png
  echo "Texts on the player:"; adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | head -60
  fail "The second album does not play after the first"
fi
metric album_switch_to_sound_s "$switched"
metric album_switch_silence_s "$track_tapped"
# The first album used to stop at the album tap, so the silence was the whole switch.
[ $(($(date +%s) - track_tapped)) -le 10 ] || fail "The second album's track took over 10 s to sound after its tap"
# ilia, v0.1.51: the bar kept the first album's cover after the switch.
for _ in $(seq 20); do
  [ "$(python3 "$here/cover.py")" != "$first_cover" ] && break
  sleep 1
done || fail "The player bar keeps the first album's cover after switching to the second"
adb exec-out screencap -p > screen-second-album.png
# From the artists chip to the artist's page: a tap shows the artist's own albums under the name.
python3 "$here/tap.py" "Поиск" || fail "No search tab"
python3 "$here/tap.py" "=Исполнители" || fail "No artists chip"
sleep 1
# The heart on the artist's row: the library shows them under "Любимые исполнители", checked after the restart.
python3 "$here/tap.py" "В любимые исполнители: Pink Floyd" || fail "No like button on the artist row"
await_desc "Убрать из любимых исполнителей: Pink Floyd" 5 || fail "The artist's heart did not like the artist"
adb logcat -c
python3 "$here/tap.py" "=Pink Floyd" || fail "The artists chip lists no Pink Floyd"
artist_tapped=$(date +%s)
for _ in $(seq 60); do
  sleep 1
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml > ui.xml
  # The new search's answer (its albums' prefetch starts with it), the name on top of the page, album rows of
  # the band (a heart each, besides the player bar's; Deezer and iTunes rows carry no year) and no artists list.
  adb logcat -d -s peerlude:I | grep -q "prefetch «" && grep -q 'text="Pink Floyd"' ui.xml &&
    ! grep -q 'text="Исполнитель"' ui.xml && [ "$(grep -oE 'альбом(ы|ов): Pink Floyd — ' ui.xml | wc -l)" -ge 2 ] && break
done || {
  grep -oE 'text="[^"]+"' ui.xml | head -30
  fail "A tap on the artist does not list the artist's albums"
}
metric artist_tap_to_albums_s "$artist_tapped"
# A track found in the tracks tab: its tap opens the track's album and plays that track, with no second tap.
python3 "$here/tap.py" "Поиск" || fail "No search tab"
# The chips scroll sideways on a narrow screen: the last one can be past the edge.
python3 "$here/tap.py" "=Треки" || {
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml > ui.xml
  y="$(python3 -c 'import re, sys, xml.etree.ElementTree as ET; b = [list(map(int, re.findall(r"\d+", n.get("bounds")))) for n in ET.parse(sys.argv[1]).iter("node") if n.get("text") == "Альбомы"][0]; print((b[1] + b[3]) // 2)' ui.xml)"
  width="$(adb shell wm size | grep -o '[0-9]*x' | tail -1 | tr -d x)"
  adb shell input swipe $((width * 9 / 10)) "$y" $((width / 10)) "$y" 500
  sleep 1
  python3 "$here/tap.py" "=Треки" || { grep -oE 'text="[^"]+"' ui.xml | head -30; false; }
} || fail "No tracks chip"
python3 "$here/tap.py" "Строка поиска" || fail "No search field"
# shellcheck disable=SC2046  # one key code per word: end of the line, then delete back and forward (the field keeps its text)
adb shell input keyevent 123 $(printf '67 112 %.0s' $(seq 60))
adb shell input text "Pink%sFloyd%sComfortably%sNumb"
# No search key: the tracks show as the typing pauses, before the albums' catalogs all answer.
typed=$(date +%s)
for _ in $(seq 30); do
  sleep 1
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml | grep -q 'text="Comfortably Numb"' && break
done || fail "Typing shows no Comfortably Numb in the tracks tab"
metric typed_to_tracks_s "$typed"
adb logcat -d -s peerlude | grep -E 'catalog [A-Za-z]+: |seen «' | tail -6
# What the search showed before, looked up as the user types: rows at once, offline too.
seen="$(adb logcat -d -s peerlude | grep -oE 'seen «.*»: .* in [0-9]+ ms' | tail -1)"
echo "METRIC seen_lookup_ms=$(echo "$seen" | grep -oE '[0-9]+ ms$' | grep -oE '[0-9]+' || echo none)" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# In the app, from the last keystroke to the first rows handed to the screen, without adb's typing and dumps: ilia,
# 2026-11-30, wants it under a second.
first="$(adb logcat -d -s peerlude | grep -oE 'first rows «Pink Floyd Comfortably Numb» by .*: [0-9]+ ms' | tail -1)"
echo "$first"
echo "METRIC typed_to_rows_ms=$(echo "$first" | grep -oE '[0-9]+ ms$' | grep -oE '[0-9]+' || echo none)" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# The search key hides the keyboard, which would take the tap on a row; the query is searched already.
python3 "$here/tap.py" "Найти" || fail "No search button"
for _ in $(seq 30); do
  sleep 1
  python3 "$here/tap.py" "=Comfortably Numb" && break
done || fail "The tracks tab shows no Comfortably Numb"
track_found=$(date +%s)
for _ in $(seq 120); do
  sleep 1
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml > ui.xml
  # Its title on the player bar: its row in a long album can be below the screen.
  grep -q 'content-desc="Пауза"' ui.xml && grep -q 'text="Comfortably Numb"' ui.xml && break
done || {
  adb exec-out screencap -p > screen-track-search.png
  grep -oE '(text|content-desc)="[^"]+"' ui.xml | head -40
  fail "A track tapped in the search does not play"
}
metric search_track_tap_to_sound_s "$track_found"
# The found tracks whose opening was fetched before the tap, and how long each took.
adb logcat -d -s peerlude | grep -E 'warm «' | tail -20
echo "METRIC tracks_warmed=$(adb logcat -d -s peerlude | grep -cE 'warm «.*»: true')" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# The albums again for the steps below; the chips may still be scrolled to the last one.
python3 "$here/tap.py" "Поиск" || fail "No search tab"
python3 "$here/tap.py" "=Альбомы" || {
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml > ui.xml
  y="$(python3 -c 'import re, sys, xml.etree.ElementTree as ET; b = [list(map(int, re.findall(r"\d+", n.get("bounds")))) for n in ET.parse(sys.argv[1]).iter("node") if n.get("text") == "Треки"][0]; print((b[1] + b[3]) // 2)' ui.xml)"
  width="$(adb shell wm size | grep -o '[0-9]*x' | tail -1 | tr -d x)"
  adb shell input swipe $((width / 10)) "$y" $((width * 9 / 10)) "$y" 500
  sleep 1
  python3 "$here/tap.py" "=Альбомы"
} || fail "No albums chip"
# Then an album that only NNM-Club had on 2026-11-28 (Rutor and Knaben find nothing), so the release comes
# from the fallback source, by the magnet of its topic. A Latin name: "input text" types ASCII only.
python3 "$here/tap.py" "Поиск" || fail "No search tab"
# The artist page left the search on its artists chip: back to the albums.
python3 "$here/tap.py" "=Альбомы" || fail "No albums chip"
python3 "$here/tap.py" "Строка поиска" || fail "No search field"
# shellcheck disable=SC2046  # one key code per word: end of the line, then delete back and forward (the field keeps its text)
adb shell input keyevent 123 $(printf '67 112 %.0s' $(seq 60))
adb shell input text "Little%sBig%sAntipositive"
python3 "$here/tap.py" "Найти" || fail "No search button"
for i in $(seq 40); do
  sleep 1
  [ $((i % 15)) -eq 0 ] && python3 "$here/tap.py" "Найти" > /dev/null
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml | grep -qi 'text="Antipositive' || continue
  python3 "$here/tap.py" "Little Big · " && break
  # Without MusicBrainz (HTTP 502 and timeouts on 2026-11-30) the row has no year: its title, not the search field's.
  adb shell cat /sdcard/ui.xml > ui.xml
  xy="$(python3 -c 'import re, sys, xml.etree.ElementTree as ET; b = [list(map(int, re.findall(r"\d+", n.get("bounds")))) for n in ET.parse(sys.argv[1]).iter("node") if n.get("text", "").startswith("Antipositive")][0]; print((b[0] + b[2]) // 2, (b[1] + b[3]) // 2)' ui.xml)"
  # shellcheck disable=SC2086  # "x y": two arguments
  [ -n "$xy" ] && adb shell input tap $xy && break
done || fail "The catalog shows no Little Big album for Antipositive"
tapped=$(date +%s)
playing=
# Its magnet has no tracker, the peers come from the DHT alone, and on 2026-11-28 the few seeds gave nothing for
# minutes to 2 of 4 runs while every open PR played from them at once. So a silent swarm gets a second album of
# the same source; a torrent the app stopped is a breakage and fails at once. One of the two must still sound.
for attempt in 1 2; do
  if [ "$attempt" = 2 ]; then
    python3 "$here/tap.py" "Поиск" > /dev/null && python3 "$here/tap.py" "Antipositive, Pt. 1" || break
    tapped=$(date +%s)
  fi
  if await_tracks 120; then
    play_first_track 90 && playing=yes
  fi
  # The app starts a stopped torrent again by itself, so the screen no longer shows it; its log does.
  restarts=$(adb logcat -d -s peerlude:I | grep -c 'restart «')
  [ "$restarts" -eq 0 ] || fail "A torrent stopped on an error and the app had to restart it ($restarts times)"
  [ -n "$playing" ] && break
done
echo "METRIC nnm_album_attempts=$attempt" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
echo "METRIC torrent_restarts=$restarts" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
adb exec-out screencap -p > screen-nnm-album.png
echo "Texts with the NNM-Club album:"; adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | head -40
[ -n "$playing" ] || fail "The album that only NNM-Club has does not play"
# A stopped torrent plays what it already has: 2 of the 8 runs that passed here on 2026-11-28 showed "End of file".
adb shell cat /sdcard/ui.xml | grep -q 'text="Ошибка: ' && fail "The NNM-Club album plays, but the screen shows an error"
metric nnm_album_tap_to_sound_s "$tapped"
# Then back to the album before, as a user who changed his mind: its release is already in the session and its
# first pieces on disk, so it must play without opening anything again.
python3 "$here/tap.py" "Поиск" || fail "No search tab"
python3 "$here/tap.py" "Строка поиска" || fail "No search field"
# shellcheck disable=SC2046  # one key code per word: end of the line, then delete back and forward (the field keeps its text)
adb shell input keyevent 123 $(printf '67 112 %.0s' $(seq 60))
adb shell input text "Pink%sFloyd%sWish%sYou%sWere%sHere"
python3 "$here/tap.py" "Найти" || fail "No search button"
found=
for _ in $(seq 75); do
  sleep 1
  # As for the second album: the keyboard covers the rows below the first.
  adb shell dumpsys input_method | grep -q 'mInputShown=true' && adb shell input keyevent 4
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml | grep -q 'text="Wish You Were Here"' || continue
  found=yes
  python3 "$here/tap.py" "Pink Floyd · " && break
done || fail "The catalog shows no Pink Floyd album for Wish You Were Here"
[ -n "$found" ] || fail "The catalog shows no Wish You Were Here row in 75 s on the way back"
returned=$(date +%s)
playing=
if await_tracks 60; then
  metric album_return_to_tracks_s "$returned"
  play_first_track 60 && playing=yes
fi
[ -n "$playing" ] || fail "The album played before does not play again after another one"
metric album_return_to_sound_s "$returned"
# Like: the heart on the album's row puts it in "Мои альбомы" of the library tab, also after a restart, and from
# where it plays again; a second tap moves it back to the listening history there.
liked='Убрать из моих альбомов: Pink Floyd — Wish You Were Here'
python3 "$here/tap.py" "Поиск" || fail "No search tab"
python3 "$here/tap.py" "В мои альбомы: Pink Floyd — Wish You Were Here" || fail "No like button on the album row"
# Settings are written to disk a moment after the tap; force-stop at once would lose them, as no user does.
sleep 3
adb shell am force-stop "$package"
adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1
for _ in $(seq 20); do
  python3 "$here/tap.py" "Поиск" > /dev/null && break
  sleep 1
done
python3 "$here/tap.py" "Библиотека" || fail "No library tab"
adb shell uiautomator dump /sdcard/ui.xml > /dev/null
adb shell cat /sdcard/ui.xml | grep -q 'text="Мои альбомы"' && adb shell cat /sdcard/ui.xml | grep -q "content-desc=\"$liked" || {
  adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | head -30
  fail "The liked album is not in Мои альбомы after a restart"
}
adb shell cat /sdcard/ui.xml | grep -q 'text="Любимые исполнители"' &&
  adb shell cat /sdcard/ui.xml | grep -q 'content-desc="Убрать из любимых исполнителей: Pink Floyd"' ||
  fail "The liked artist is not in Любимые исполнители after a restart"
# Taken back at once: its row above the albums pushed them under the player bar on small screens.
python3 "$here/tap.py" "Убрать из любимых исполнителей: Pink Floyd" || fail "No unlike button on the liked artist"
sleep 1
adb shell uiautomator dump /sdcard/ui.xml > /dev/null
adb shell cat /sdcard/ui.xml | grep -q 'text="Любимые исполнители"' &&
  fail "Любимые исполнители still shows after the only artist like was taken back"
adb exec-out screencap -p > screen-liked.png
python3 "$here/tap.py" "=Wish You Were Here" || fail "No liked album row"
tapped=$(date +%s)
playing=
if await_tracks 60; then
  metric liked_album_tap_to_tracks_s "$tapped"
  play_first_track 60 && playing=yes
fi
[ -n "$playing" ] || fail "The liked album does not play after a restart"
metric liked_album_tap_to_sound_s "$tapped"
python3 "$here/tap.py" "Библиотека" || fail "No library tab"
python3 "$here/tap.py" "$liked" || fail "No unlike button on the liked album"
sleep 1
adb shell uiautomator dump /sdcard/ui.xml > /dev/null
adb shell cat /sdcard/ui.xml | grep -q 'text="Мои альбомы"' && fail "Мои альбомы still shows after the only like was taken back"
adb shell cat /sdcard/ui.xml | grep -q 'text="История прослушивания"' || fail "No listening history"
# Every row its own cover: on v0.1.53 the history showed one album's cover on several rows (ilia).
for _ in $(seq 20); do
  covers="$(python3 "$here/cover.py" "The Dark Side of the Moon" "Wish You Were Here")" &&
    [ "$(echo "$covers" | sort -u | wc -l)" -eq 2 ] && break
  sleep 1
done || {
  echo "$covers"
  adb exec-out screencap -p > screen-history.png
  fail "Two albums of the history show the same cover"
}
# The artists of the library, and a tap shows that artist's albums alone.
python3 "$here/tap.py" "=Исполнители" || fail "No artists chip in the library"
sleep 1
python3 "$here/tap.py" "=Pink Floyd" || fail "The library lists no Pink Floyd among its artists"
sleep 1
adb shell uiautomator dump /sdcard/ui.xml > /dev/null
adb shell cat /sdcard/ui.xml > ui.xml
grep -q 'text="Wish You Were Here"' ui.xml && ! grep -qi 'text="Little Big' ui.xml && ! grep -q 'text="Исполнитель"' ui.xml || {
  grep -oE 'text="[^"]+"' ui.xml | head -30
  fail "A tap on an artist in the library does not show that artist's albums alone"
}
# «Треки»: the track liked on the player bar, after the restart too; a tap plays it, its heart takes the like back.
python3 "$here/tap.py" "=Треки" || fail "No tracks chip in the library"
await_desc "Убрать из любимых треков: $liked_track" 5 || {
  adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | head -30
  fail "The track liked on the player bar is not in the library's «Треки»"
}
adb exec-out screencap -p > screen-liked-tracks.png
python3 "$here/tap.py" "=$liked_title" || fail "No row for the liked track"
tapped=$(date +%s)
for _ in $(seq 60); do
  sleep 1
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml > ui.xml
  # On the bar and in the list: the liked track plays, not the one before.
  grep -q 'content-desc="Пауза"' ui.xml && [ "$(grep -oF "text=\"$liked_title\"" ui.xml | wc -l)" -ge 2 ] && break
done || fail "A tap on the liked track «$liked_title» does not play it"
metric liked_track_tap_to_sound_s "$tapped"
python3 "$here/tap.py" "Библиотека" || fail "No library tab"
python3 "$here/tap.py" "=Треки" || fail "No tracks chip in the library"
python3 "$here/tap.py" "Убрать из любимых треков: $liked_track" || fail "No unlike button on the liked track"
await_text "Здесь появятся треки" 5 || fail "«Треки» still lists the track after its like was taken back"
# «Треки» held one track, so its queue ends with it: the track change below needs an album's queue again.
python3 "$here/tap.py" "=Альбомы" || fail "No albums chip in the library"
tap_scrolling "=The Dark Side of the Moon" || fail "No The Dark Side of the Moon in the library"
await_desc "Трек 1. " 60 || fail "The album from the library shows no tracks"
python3 "$here/tap.py" "Трек 1. " || fail "No first track in the album"
await_desc "Пауза" 60 || fail "The album's first track does not play"
adb shell input keyevent 4
sleep 1
# The library's own search, as typed: back to all albums, then "Wish" keeps only that album.
python3 "$here/tap.py" "=Альбомы" || fail "No albums chip in the library"
python3 "$here/tap.py" "Поиск в библиотеке" || fail "No search field in the library"
adb shell input text "Wish"
adb shell dumpsys input_method | grep -q "mInputShown=true" && adb shell input keyevent 4
sleep 1
adb shell uiautomator dump /sdcard/ui.xml > /dev/null
adb shell cat /sdcard/ui.xml > ui.xml
grep -q 'text="Wish You Were Here"' ui.xml && ! grep -q 'text="The Dark Side of the Moon"' ui.xml || {
  grep -oE 'text="[^"]+"' ui.xml | head -30
  fail "The library's search does not keep only the albums it names"
}
# Which releases the three albums opened and how long each search and each try took.
adb logcat -d -s peerlude:I | grep -E "search|open" | tail -30
echo "::endgroup::"
if ! adb shell pidof "$package" > /dev/null; then
  adb logcat -d -b crash
  adb logcat -d | grep -E "AndroidRuntime|$package|ExoPlayer|MediaSession" | tail -80
  echo "::error::The app died after a track was picked"
  exit 1
fi
adb logcat -d -b crash | tail -40
adb logcat -d | grep -iE "ExoPlayerImpl|PlaybackException|TorrentDataSource" | tail -20
echo "Played a track."

# The same path in English, the default language, through the per-app language of Android 13+: it must find the
# album and play it with English texts. The album is cached by now, so this takes seconds.
if [ "$sdk" -ge 33 ]; then
  echo "::group::Find an album and play it in English"
  adb shell am force-stop "$package"
  adb shell cmd locale set-app-locales "$package" --locales en-US
  adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1
  for _ in $(seq 20); do
    python3 "$here/tap.py" "=Search" && break
    sleep 1
  done || fail "No Search tab in English"
  python3 "$here/tap.py" "Search field" || fail "No search field in English"
  # shellcheck disable=SC2046  # one key code per word: end of the line, then delete back and forward
  adb shell input keyevent 123 $(printf '67 112 %.0s' $(seq 60))
  adb shell input text "Pink%sFloyd%sThe%sDark%sSide%sof%sthe%sMoon"
  python3 "$here/tap.py" "=Find" || fail "No Find button in English"
  for i in $(seq 60); do
    sleep 1
    [ $((i % 15)) -eq 0 ] && python3 "$here/tap.py" "=Find" > /dev/null
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml | grep -q 'text="Pink Floyd · 1973"' || continue
    # The other catalogs' rows still arrive and move the list: tap once it has settled.
    sleep 3
    python3 "$here/tap.py" "Pink Floyd · 1973" && break
  done || fail "The catalog shows no Pink Floyd album of 1973 in English"
  # As in Russian: the album tap opens its track list, and the first track the release holds starts the sound.
  for _ in $(seq 90); do
    sleep 1
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    track="$(adb shell cat /sdcard/ui.xml | grep -oE 'content-desc="Track [0-9]+\. [^"]*"' | head -1 | sed 's/^content-desc="//; s/"$//')"
    [ -n "$track" ] && python3 "$here/tap.py" "$track" > /dev/null && break
  done || fail "No track list in English"
  playing=
  for _ in $(seq 60); do
    sleep 1
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    if adb shell cat /sdcard/ui.xml | grep -q 'content-desc="Pause"'; then
      playing=yes
      break
    fi
  done
  adb exec-out screencap -p > screen-english.png
  [ -n "$playing" ] || fail "The album does not play in English"
  adb shell cmd locale set-app-locales "$package" --locales ru-RU
  echo "::endgroup::"
fi

# The join of two tracks of the album that plays, without a crossfade and with one: the silence between them.
echo "::group::Track change"
python3 -u "$here/track-gap.py" > track-gap.log 2>&1
gap=$?
cat track-gap.log
grep "^METRIC" track-gap.log >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
adb exec-out screencap -p > screen-track-gap.png
[ "$gap" -eq 0 ] || fail "No automatic track change"
echo "::endgroup::"

# ilia's listening scenario: album after album of several artists, quick hops, and going back to one heard before.
echo "::group::Listening scenario"
# Unbuffered and into a file: the emulator runner's shell has no /dev/stderr to tee into.
python3 -u "$here/scenario.py" > scenario.log 2>&1
scenario=$?
cat scenario.log
grep "^METRIC" scenario.log >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
[ "$scenario" -eq 0 ] || fail "The listening scenario failed"
adb shell pidof "$package" > /dev/null || fail "The app died in the listening scenario"
echo "::endgroup::"

# The vibe button's glow redraws every frame: frames, jank and the app's CPU over 10 s on the vibe tab, as METRIC $1_*.
frame_cost() {
  local pid ticks
  pid=$(adb shell pidof "$package" | tr -d '\r')
  adb shell dumpsys gfxinfo "$package" reset > /dev/null
  ticks=$(adb shell cat "/proc/$pid/stat" | awk '{ print $14 + $15 }')
  sleep 10
  ticks=$(($(adb shell cat "/proc/$pid/stat" | awk '{ print $14 + $15 }') - ticks))
  adb shell dumpsys gfxinfo "$package" > gfx.txt
  {
    echo "METRIC $1_frames_10s=$(grep -m1 -oE 'Total frames rendered: [0-9]+' gfx.txt | grep -oE '[0-9]+$')"
    echo "METRIC $1_frame_p90_ms=$(grep -m1 -oE '90th percentile: [0-9]+' gfx.txt | grep -oE '[0-9]+$')"
    echo "METRIC $1_janky_pct=$(grep -m1 -oE 'Janky frames: [0-9]+ \([0-9.]+' gfx.txt | grep -oE '[0-9.]+$')"
    # Clock ticks are 1/100 s: ticks over 10 s are a percent of one core times 10.
    echo "METRIC $1_cpu_pct=$(awk -v t="$ticks" 'BEGIN { printf "%.1f", t / 10 }')"
  } | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
}
# "Мой вайб": one tap plays a stream of tracks by the user's favorite artists (Pink Floyd from the poll), each from
# its album's release; the player's next button skips to the next one (the vibe button has no skip of its own).
echo "::group::My vibe"
await_desc "Пауза" 1 && python3 "$here/tap.py" "Пауза" > /dev/null
python3 "$here/tap.py" "=Мой вайб" || fail "No vibe tab"
await_desc "Слушать" 10 || fail "No play button on the vibe tab"
frame_cost vibe_idle
adb exec-out screencap -p > screen-vibe-idle.png
echo "SCREEN vibe-idle.jpg base64: $(convert screen-vibe-idle.png -resize 540x -quality 75 jpg:- | base64 -w0)"
# The aura pushes the chips below a small screen's edge: scroll to them from mid-screen (the player bar at the
# bottom does not scroll), then back up to the button.
read -r width height <<< "$(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1 | tr x ' ')"
chip=
for _ in 1 2 3 4; do
  python3 "$here/tap.py" "=Любимое" > /dev/null && chip=1 && break
  adb shell input swipe $((width / 2)) $((height / 2)) $((width / 2)) $((height / 5)) 800
  sleep 1
done
[ -n "$chip" ] || fail "No taste chips on the vibe tab"
# ilia, 2026-12-02: with "In my language" the vibe stopped on "no tracks" and "no albums on the trackers". Pink
# Floyd sings in English and the emulator speaks Russian: the vibe must widen its search and play by itself.
chip=
for _ in 1 2 3 4; do
  python3 "$here/tap.py" "=На моём языке" > /dev/null && chip=1 && break
  adb shell input swipe $((width / 2)) $((height / 2)) $((width / 2)) $((height / 5)) 800
  sleep 1
done
[ -n "$chip" ] || fail "No language chips on the vibe tab"
for _ in 1 2 3 4; do adb shell input swipe $((width / 2)) $((height / 5)) $((width / 2)) $((height / 2)) 300; done
sleep 1
python3 "$here/tap.py" "=Слушать" || fail "No play button on the vibe tab"
started=$(date +%s)
await_desc "Пауза" 240 || { adb logcat -d -s peerlude:I | grep -i vibe | tail -20; fail "The vibe played nothing"; }
metric vibe_play_to_sound_s "$started"
misses="$(adb logcat -d -s peerlude:I | grep -oE 'vibe sounds after [0-9]+ misses' | tail -1 | grep -oE '[0-9]+')"
echo "METRIC vibe_misses_before_sound=${misses:-0}" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
adb logcat -d -s peerlude:I | grep -E 'vibe: (none in|nothing to play)' | tail -5
# The settings just changed, so nothing was prepared: this is the tap without a head start.
vibe_ms() { adb logcat -d -s peerlude:I | grep -oE "$1" | tail -1 | grep -oE '[0-9]+ ms' | grep -oE '[0-9]+'; }
cold="$(vibe_ms 'vibe tap to sound: [0-9]+ ms')"
[ -n "$cold" ] && echo "METRIC vibe_unprepared_tap_to_sound_ms=$cold" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# ilia, 2026-11-30: "треки не переключаются быстро", fetch five tracks ahead. While a track plays the vibe fetches the
# next ones' openings ("vibe ahead N"); three quick skips must each sound at once from that window.
for _ in $(seq 120); do
  adb logcat -d -s peerlude:I | grep -q 'vibe ahead 3: ' && break
  sleep 1
done
echo "METRIC vibe_ahead_after_play=$(adb logcat -d -s peerlude:I | grep -oE 'vibe ahead [0-9]+: ' | tail -1 | grep -oE '[0-9]+')" |
  tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
skips=
python3 "$here/tap.py" "Открыть плеер" || fail "No mini player while the vibe plays"
await_desc "Следующий трек" 10 || fail "No next button in the player while the vibe plays"
for skip in 1 2 3; do
  sounded_before="$(adb logcat -d -s peerlude:I | grep -c 'vibe tap to sound: ')"
  python3 "$here/tap.py" "=Следующий трек" || fail "No next button in the player while the vibe plays"
  started=$(date +%s)
  sleep 1
  for _ in $(seq 240); do
    [ "$(adb logcat -d -s peerlude:I | grep -c 'vibe tap to sound: ')" -gt "$sounded_before" ] && break
    sleep 1
  done
  ms="$(vibe_ms 'vibe tap to sound: [0-9]+ ms')"
  [ "$(adb logcat -d -s peerlude:I | grep -c 'vibe tap to sound: ')" -gt "$sounded_before" ] ||
    { adb logcat -d -s peerlude:I | grep -i vibe | tail -20; fail "The vibe's next track did not play after skip $skip"; }
  [ "$skip" = 1 ] && metric vibe_next_to_sound_s "$started"
  echo "Skip $skip: sound in $ms ms"
  skips="$skips $ms"
done
# Back to the vibe tab for the aura's screenshot and frame cost.
adb shell input keyevent 4
sleep 1
echo "METRIC vibe_skip_to_sound_ms_max=$(echo $skips | tr ' ' '\n' | sort -n | tail -1)" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
echo "METRIC vibe_skip_to_sound_ms_median=$(echo $skips | tr ' ' '\n' | sort -n | sed -n 2p)" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
adb logcat -d -s peerlude:I | grep -i vibe | tail -10
# ilia, 2026-12-01: "after the first track the next one did not start". A vibe track plays to its end, screen on
# and then off, and the next one must sound by itself from the window.
python3 -u "$here/vibe-end.py" > vibe-end.log 2>&1
vibe_end=$?
cat vibe-end.log
grep "^METRIC" vibe-end.log >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
[ "$vibe_end" -eq 0 ] || fail "The vibe's next track did not play after the one before ended"
# Skips 2 and 3 came seconds into their tracks: early skips the vibe learns from (vibe_early_skip_rate).
learned="$(adb logcat -d -s peerlude:I | grep -oE 'early skips [0-9]+ of [0-9]+' | tail -1)"
[ -n "$learned" ] || fail "The vibe learned nothing from the skip"
echo "$learned" | awk '{ printf "METRIC vibe_early_skip_rate=%.2f\n", $3 / $5 }' | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# The album of the vibe's track playing, as "artist — title", from the app's log.
vibe_album() {
  adb logcat -d -s peerlude:I | grep -E 'vibe «[^»]*» of «[^»]*»: .* in [0-9]+ ms' | grep -v ': null in' | tail -1 |
    sed -E 's/.* of «//; s/»: .*//'
}
album="$(vibe_album)"
[ -n "$album" ] || fail "The vibe logged no album it plays"
# The full player names the artist even while the track waits for data, when the bar shows the loading line
# instead (vibe-end.py may leave the track waiting near its end on a slow swarm).
python3 "$here/tap.py" "Открыть плеер" > /dev/null
check_metadata "${album%% — *}" "${album#* — }" "Vibe"
python3 "$here/tap.py" "Свернуть плеер" > /dev/null
adb exec-out screencap -p > screen-vibe.png
frame_cost vibe_playing
# The aura moving to the music, for the PR and the owner: 8 s of the screen, printed like the screenshots.
adb shell screenrecord --time-limit 8 --bit-rate 1500000 /sdcard/vibe.mp4 || true
adb pull /sdcard/vibe.mp4 vibe.mp4 > /dev/null 2>&1 && echo "VIDEO vibe.mp4 base64: $(base64 -w0 vibe.mp4)"
echo "SCREEN vibe.jpg base64: $(convert screen-vibe.png -resize 540x -quality 75 jpg:- | base64 -w0)"
echo "::endgroup::"

# ilia, 2026-11-30: "моя волна могла работать без интернета, на локальных треках". With the network off, the
# vibe's next track comes from the tracks whole on the device (the local seeder's album above).
echo "::group::My vibe offline"
adb shell svc wifi disable
adb shell svc data disable
sleep 5
python3 "$here/tap.py" "Открыть плеер" || fail "No mini player while the vibe plays offline"
await_desc "Следующий трек" 10 || fail "No next button in the player while the vibe plays offline"
python3 "$here/tap.py" "=Следующий трек" || fail "No next button in the player while the vibe plays offline"
started=$(date +%s)
adb shell input keyevent 4
sleep 1
for _ in $(seq 60); do
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml > ui.xml
  ! grep -q 'text="Подбираю трек' ui.xml && grep -q 'content-desc="Пауза"' ui.xml && break
  sleep 1
done
offline_log="$(adb logcat -d -s peerlude:I | grep -i vibe | tail -10)"
adb shell svc wifi enable
adb shell svc data enable
echo "$offline_log"
echo "$offline_log" | grep -qE 'vibe: offline, [1-9][0-9]* tracks on the device' ||
  fail "The vibe did not take the device's tracks with the network off"
grep -q 'text="Подбираю трек' ui.xml && fail "The vibe played nothing offline"
grep -q 'content-desc="Пауза"' ui.xml || fail "The vibe played nothing offline"
metric vibe_offline_next_to_sound_s "$started"
# The network comes back before the next step's app start needs it.
sleep 5
echo "::endgroup::"

# ilia, 2026-12-03: "if no track is found for my vibe in 3 seconds, play a local one". HTTP and HTTPS are dropped,
# so every search and catalog call hangs as on a dead connection while the network stays up; taking the taste chip
# back (a chip toggles) empties the window of fetched tracks. The next track must come from the device after the 3 s, not after the search.
echo "::group::My vibe on a slow search"
# Taps a vibe chip below the aura, scrolling down to it from mid-screen, then scrolls back up.
tap_vibe_chip() {
  local found=
  for _ in 1 2 3 4; do
    python3 "$here/tap.py" "=$1" > /dev/null && found=1 && break
    adb shell input swipe $((width / 2)) $((height / 2)) $((width / 2)) $((height / 5)) 800
    sleep 1
  done
  for _ in 1 2 3 4; do adb shell input swipe $((width / 2)) $((height / 5)) $((width / 2)) $((height / 2)) 300; done
  [ -n "$found" ]
}
for ipt in iptables ip6tables; do
  adb shell "$ipt" -I OUTPUT -p tcp --dport 443 -j DROP
  adb shell "$ipt" -I OUTPUT -p tcp --dport 80 -j DROP
done
tap_vibe_chip "Любимое" || fail "No taste chips on the vibe tab"
sleep 2
python3 "$here/tap.py" "Открыть плеер" || fail "No mini player while the vibe plays on a slow search"
await_desc "Следующий трек" 10 || fail "No next button in the player while the vibe plays on a slow search"
sounded_before="$(adb logcat -d -s peerlude:I | grep -cE 'vibe (tap|end) to sound: ')"
python3 "$here/tap.py" "=Следующий трек" || fail "No next button in the player while the vibe plays on a slow search"
started=$(date +%s)
# The device track playing may end by itself meanwhile: then the app logs "end" for the same wait.
for _ in $(seq 30); do
  [ "$(adb logcat -d -s peerlude:I | grep -cE 'vibe (tap|end) to sound: ')" -gt "$sounded_before" ] && break
  sleep 1
done
slow_log="$(adb logcat -d -s peerlude:I | grep -i vibe | tail -10)"
for ipt in iptables ip6tables; do
  adb shell "$ipt" -D OUTPUT -p tcp --dport 443 -j DROP
  adb shell "$ipt" -D OUTPUT -p tcp --dport 80 -j DROP
done
echo "$slow_log"
[ "$(adb logcat -d -s peerlude:I | grep -cE 'vibe (tap|end) to sound: ')" -gt "$sounded_before" ] ||
  fail "The vibe played nothing in 30 s on a slow search"
echo "$slow_log" | grep -q 'vibe: nothing online in [0-9]* ms, .* from the device' ||
  fail "The vibe did not play a device track on a slow search"
metric vibe_slow_search_next_to_sound_s "$started"
echo "METRIC vibe_slow_search_next_to_sound_ms=$(vibe_ms 'vibe (tap|end) to sound: [0-9]+ ms')" |
  tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
adb shell input keyevent 4
sleep 1
# The taste the later steps expect, picked again.
tap_vibe_chip "Любимое" || fail "No taste chips on the vibe tab"
echo "::endgroup::"

# ilia, 2026-11-30: the first tap on "Мой вайб" after opening the app took long. The app now picks the first track
# at launch and fetches its opening (kept from the last run), so the tap sounds at once.
echo "::group::My vibe prepared at launch"
adb shell am force-stop "$package"
adb logcat -c
adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1
for _ in $(seq 120); do
  sleep 1
  adb logcat -d -s peerlude:I | grep -q 'vibe ready «' && break
done
adb logcat -d -s peerlude:I | grep -i vibe | tail -10
prepared="$(vibe_ms 'vibe ready «[^»]*» in [0-9]+ ms')"
[ -n "$prepared" ] || fail "The vibe prepared no track in 120 s after launch"
echo "METRIC vibe_prepare_ms=$prepared" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
python3 "$here/tap.py" "=Мой вайб" || fail "No vibe tab after the restart"
python3 "$here/tap.py" "=Слушать" || fail "No play button on the vibe tab after the restart"
started=$(date +%s)
await_desc "Пауза" 120 || { adb logcat -d -s peerlude:I | grep -i vibe | tail -20; fail "The prepared vibe played nothing"; }
metric vibe_prepared_play_to_sound_s "$started"
ready="$(vibe_ms 'vibe tap to sound: [0-9]+ ms')"
[ -n "$ready" ] && echo "METRIC vibe_tap_to_sound_ms=$ready" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
album="$(vibe_album)"
[ -n "$album" ] || fail "The prepared vibe logged no album it plays"
check_metadata "${album%% — *}" "${album#* — }" "Prepared vibe"
echo "::endgroup::"

# Voice search: the microphone beside the search field hands the heard words to the search, which shows albums.
# The emulators cannot speak, so voice-stub.apk (.github/voice-stub) "hears" a fixed query at once.
echo "::group::Search by voice"
# Google images have one (Speech Services), which cannot hear the emulator: set aside so no chooser comes up.
recognizers="$(adb shell cmd package query-activities -a android.speech.action.RECOGNIZE_SPEECH |
  grep -oE 'packageName=[^ ]+' | sed 's/packageName=//' | tr -d '\r' | grep -vx io.github.ilevs.peerlude.voicestub | sort -u)"
for p in $recognizers; do adb shell pm disable-user --user 0 "$p" > /dev/null || echo "::warning::Cannot disable $p"; done
python3 "$here/tap.py" "=Поиск" || fail "No search tab"
adb logcat -c
python3 "$here/tap.py" "Голосовой поиск" || fail "No voice search button beside the search field"
spoken=$(date +%s)
for i in $(seq 60); do
  sleep 1
  [ $((i % 15)) -eq 0 ] && python3 "$here/tap.py" "Найти" > /dev/null
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml > ui.xml
  grep -q 'text="Radiohead · 1997"' ui.xml && break
done || { grep -oE 'text="[^"]+"' ui.xml | head -30; fail "Voice search shows no Radiohead album of 1997"; }
metric voice_to_albums_s "$spoken"
adb logcat -d -s peerlude:I | grep -E 'voice «|first rows «Radiohead' | tail -4
# In the app, from the recognizer's answer to the first rows, as typed_to_rows_ms is from the last keystroke.
first="$(adb logcat -d -s peerlude | grep -oE 'first rows «Radiohead OK Computer» by .*: [0-9]+ ms' | tail -1)"
echo "METRIC voice_to_rows_ms=$(echo "$first" | grep -oE '[0-9]+ ms$' | grep -oE '[0-9]+' || echo none)" |
  tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# On along the path: the album found by voice opens its tracks.
python3 "$here/tap.py" "Radiohead · 1997" || fail "The album found by voice cannot be tapped"
await_desc "Трек 1" 60 || fail "The album found by voice shows no tracks"
adb exec-out screencap -p > screen-voice.png
adb uninstall io.github.ilevs.peerlude.voicestub > /dev/null
for p in $recognizers; do adb shell pm enable --user 0 "$p" > /dev/null; done
echo "::endgroup::"

# Soulseek, the fallback source: the tracker proxy points nowhere, so the trackers and the Internet Archive fail
# and the catalog album must come from Soulseek, the way a user hears an album the trackers do not have. A new account per run and
# emulator: the server drops a session when the same name logs in elsewhere, and a fixed name once stopped
# accepting its password (API 37.0 on 2026-11-28). The server registers an unknown name on its first login.
echo "::group::Play a catalog album from Soulseek"
page="$(adb shell getconf PAGE_SIZE 2>/dev/null | tr -d '\r')"
user="p2pm-${GITHUB_RUN_ID:-$(date +%s)}-${GITHUB_RUN_ATTEMPT:-1}-$(adb shell getprop ro.build.version.sdk | tr -d '\r')-${page:-4096}"
# Types $2 into the field labelled $1 (the $3-th).
type_into() {
  tap_scrolling "$1" "${3:-0}" || fail "No field $1 on the settings screen"
  adb shell input text "$2"
  # Back hides the keyboard; without a keyboard it would leave the screen.
  adb shell dumpsys input_method | grep -q "mInputShown=true" && adb shell input keyevent 4
  sleep 1
}
# The tracker step put this album in the library, which plays it from the torrent: start clean.
adb shell pm clear "$package"
adb logcat -c
adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1
sleep 10
python3 "$here/tap.py" "Пропустить" || fail "No skip button on the taste poll after clearing the data"
# The first launch's Soulseek login: a new name registers on its first login, and the app logs in at once.
await_text "Вход в Soulseek" 10 || fail "No Soulseek login after the taste poll"
type_into "Логин" "$user"
type_into "Пароль" "${SOULSEEK_PASSWORD:-peerlude-ci-not-secret}"
python3 "$here/tap.py" "Войти" || fail "No log in button on the Soulseek login"
await_text "Мой вайб" 40 || { adb logcat -d -s peerlude:I | grep "soulseek " | tail -3; fail "The Soulseek login did not lead to the app"; }
adb logcat -d -s peerlude:I | grep "soulseek " | tail -3
# A careless user: a password changed in the settings applies at the save, without a restart. A wrong one says so
# at once; put right, the login works again.
python3 "$here/tap.py" "Библиотека" > /dev/null; python3 "$here/tap.py" "Настройки" || fail "No settings button on the library tab"
# The tap may put the cursor anywhere in the field: to its end first.
tap_scrolling "Пароль" || fail "No password field"
adb shell input keyevent 123
adb shell input text "x"
adb shell dumpsys input_method | grep -q "mInputShown=true" && adb shell input keyevent 4
type_into "Адрес" "127.0.0.1"
type_into "Порт" "9"
tap_scrolling "Сохранить" || fail "No save button"
await_text "Soulseek: неверный пароль" 30 || fail "A wrong Soulseek password in the settings did not say so at the save"
# Back to the top: near the save button the first "Пароль" on screen is the proxy's.
for _ in $(seq 8); do adb shell input swipe 160 200 160 460 200; done
tap_scrolling "Пароль" || fail "No password field"
adb shell input keyevent 123 67
adb shell dumpsys input_method | grep -q "mInputShown=true" && adb shell input keyevent 4
adb logcat -c
tap_scrolling "Сохранить" || fail "No save button"
await_text "Soulseek: вход выполнен" 30 || fail "The Soulseek password put right in the settings did not log in"
ready_ms="$(adb logcat -d -s peerlude:I | grep -oE 'soulseek ready in [0-9]+ ms' | tail -1 | grep -oE '[0-9]+')"
echo "METRIC save_to_soulseek_ready_ms=$ready_ms" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
python3 "$here/tap.py" "Поиск" || fail "No search tab"
python3 "$here/tap.py" "Строка поиска" || fail "No search field"
adb shell input text "Pink%sFloyd%sThe%sDark%sSide%sof%sthe%sMoon"
python3 "$here/tap.py" "Найти" || fail "No search button"
for i in $(seq 20); do
  sleep 3
  [ $((i % 5)) -eq 0 ] && python3 "$here/tap.py" "Найти" > /dev/null
  python3 "$here/tap.py" "Pink Floyd · 1973" && break
done || fail "The catalog shows no Pink Floyd album of 1973"
# Live users are often busy, and a winner can stop sending: the app then says so, and the next tap races users
# who did not fail yet, as a user would tap again. Only an app that plays from none of three tries fails.
for attempt in 1 2 3; do
  if [ "$attempt" -gt 1 ]; then
    grep -oE 'text="Ошибка[^"]*"' ui.xml || true
    python3 "$here/tap.py" "Поиск" > /dev/null
    python3 "$here/tap.py" "Pink Floyd · 1973" || break
  fi
  tapped=$(date +%s)
  playing=
  if await_tracks 180; then
    play_first_track 60 && playing=yes && sounded=$(date +%s)
  fi
  # "Пауза" shows only while the player renders audio; the position must also move.
  if [ -n "$playing" ]; then
    sleep 6
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml > ui.xml
    position="$(grep -o 'content-desc="[0-9]*:[0-9]* / [^"]*"' ui.xml | head -1)"
    echo "Position after 6 s: $position"
    if [ -z "$position" ] || echo "$position" | grep -q 'content-desc="0:0[0-2] /'; then playing=; fi
  fi
  [ -n "$playing" ] && break
done
echo "METRIC soulseek_album_attempts=$attempt" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# Up to the first sound: the 6 s position check is not the user's wait.
if [ -n "$playing" ]; then
  echo "METRIC soulseek_album_tap_to_sound_s=$((sounded - tapped))" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
fi
if [ -z "$playing" ]; then
  adb exec-out screencap -p > screen-soulseek.png
  echo "Texts on the player:"; adb shell cat /sdcard/ui.xml | grep -o 'text="[^"]*"' | head -60
  python3 "$here/tap.py" "Поиск"; sleep 2; adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml | grep -o 'text="[^"]*Soulseek[^"]*"'
  fail "The album does not play from Soulseek"
fi
adb exec-out screencap -p > screen-soulseek.png
check_metadata "Pink Floyd" "Dark Side" "Soulseek album"
adb shell pidof "$package" > /dev/null || fail "The app died while playing from Soulseek"
echo "::endgroup::"

# Then one user's folder from the album's source menu instead of the automatic Soulseek choice. The menu lists the
# folders once Soulseek answers. Users are often busy or queue us, so a folder that sends nothing only warns, as
# long as the automatic choice plays on.
echo "::group::Pick a Soulseek folder in the source menu"
tried=
playing=
listed=$(date +%s)
for attempt in 1 2; do
  python3 "$here/tap.py" "Источник: " || fail "No source menu in the player"
  other=
  for _ in $(seq 40); do
    sleep 1
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    adb shell cat /sdcard/ui.xml > ui.xml
    other="$(menu_source " МБ/с · " "$tried")"
    [ -n "$other" ] && break
  done
  # Back closes the menu, so the next step finds the tabs.
  [ -n "$other" ] || { grep -oE 'text="[^"]+"' ui.xml | head -30; adb shell input keyevent 4; break; }
  [ "$attempt" = 1 ] && metric soulseek_folders_listed_s "$listed"
  tried="$tried$other"$'\n'
  echo "Folder $attempt: $other"
  switch_source "$other" soft && { playing=yes; break; }
done
echo "METRIC soulseek_menu_folder_attempts=$attempt" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
adb exec-out screencap -p > screen-soulseek-menu.png
if [ -n "$playing" ]; then
  metric soulseek_menu_folder_to_sound_s "$switched"
else
  echo "::warning::No Soulseek folder of the source menu sent its track; the automatic choice played on"
fi
echo "::endgroup::"

# The share button on a Soulseek track sends its slsk:// link; opened with the app closed, as on the phone of
# whoever gets it, it must find that user's folder and play the shared track.
echo "::group::Share a Soulseek track and open its link"
await_desc "Свернуть плеер" 1 || python3 "$here/tap.py" "Открыть плеер" || fail "No player bar to share from"
await_desc "Поделиться" 10 || fail "No share button in the player"
adb logcat -c
python3 "$here/tap.py" "Поделиться" || fail "No share button in the player"
slsk=
for _ in $(seq 10); do
  sleep 1
  slsk="$(adb shell logcat -d -s peerlude:I | grep -o 'share: slsk://[^ ]*' | head -1 | cut -c8- | tr -d '\r')"
  [ -n "$slsk" ] && break
done
[ -n "$slsk" ] || fail "Share on a Soulseek track did not send its slsk:// link"
echo "Shared: $slsk"
# Back out of the share sheet or the app that took the text: it sits in the app's task and would cover it later.
for _ in 1 2 3; do
  adb shell dumpsys window | grep "mCurrentFocus" | grep -q "$package" && break
  adb shell input keyevent 4
  sleep 1
done
adb shell am force-stop "$package"
slsk_opened=$(date +%s)
adb shell "am start -a android.intent.action.VIEW -p $package -d '$slsk'"
playing=
for _ in $(seq 60); do
  sleep 3
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml > ui.xml
  grep -q 'content-desc="Пауза' ui.xml && playing=yes && break
done
if [ -z "$playing" ]; then
  adb exec-out screencap -p > screen-slsk-link.png
  adb logcat -d -s peerlude:I | grep "slsk link" || true
  grep -oE 'text="[^"]+"' ui.xml | head -30
  fail "A shared slsk:// link does not play its track"
fi
echo "METRIC shared_slsk_link_to_sound_s=$(($(date +%s) - slsk_opened))" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
echo "::endgroup::"

# The debug screen's release search with the trackers still failing: it must list Soulseek folders, and a tapped
# folder must play. ilia moved the raw releases there from the search tab on 2026-11-29.
echo "::group::Play a Soulseek folder from the debug screen's release search"
# A fresh start: the settings list is left scrolled to the Soulseek fields, and "Отладка" was out of reach (API 36).
adb shell am force-stop "$package"
adb shell monkey -p "$package" -c android.intent.category.LAUNCHER 1
for _ in $(seq 20); do
  python3 "$here/tap.py" "Библиотека" > /dev/null; python3 "$here/tap.py" "Настройки" > /dev/null && break
  sleep 1
done || fail "No settings button on the library tab"
tap_scrolling "Отладка" || fail "No debug button in the settings"
sleep 1
python3 "$here/tap.py" "Раздачи" || fail "No release search on the debug screen"
sleep 2
# ilia, 2026-11-29 (v0.1.60, Pixel): searching "babangida" for releases closed the app.
adb shell input text "babangida"
adb shell dumpsys input_method | grep -q "mInputShown=true" && adb shell input keyevent 4
python3 "$here/tap.py" "=Найти" || fail "No search button on the debug screen"
# Give the trackers and Soulseek their time.
for _ in $(seq 15); do
  sleep 2
  adb shell pidof "$package" > /dev/null || break
done
adb shell uiautomator dump /sdcard/ui.xml > /dev/null
if ! adb shell pidof "$package" > /dev/null; then
  adb logcat -d -b crash
  adb logcat -d | grep -E "AndroidRuntime|$package" | tail -80
  fail "The app died searching releases for babangida"
fi
adb shell cat /sdcard/ui.xml | grep -oE 'text="[^"]+"' | head -12
python3 "$here/tap.py" "Раздачи" || python3 "$here/tap.py" "babangida" || fail "No release search on the debug screen"
sleep 2
# shellcheck disable=SC2046  # one key code per word: end of the line, then delete back and forward (the field keeps its text)
adb shell input keyevent 123 $(printf '67 112 %.0s' $(seq 60))
adb shell input text "Pink%sFloyd%sWish%sYou%sWere%sHere"
# Back hides the keyboard; without a keyboard it would leave the screen.
adb shell dumpsys input_method | grep -q "mInputShown=true" && adb shell input keyevent 4
python3 "$here/tap.py" "=Найти" || fail "No search button on the debug screen"
searched=$(date +%s)
for _ in $(seq 30); do
  sleep 2
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  adb shell cat /sdcard/ui.xml | grep -q 'text="Soulseek · ' && break
  # The trackers' errors above the list can push it below a small screen.
  adb shell input swipe 160 500 160 150 300
done
adb shell cat /sdcard/ui.xml | grep -q 'text="Soulseek · ' || {
  adb shell cat /sdcard/ui.xml | grep -oE 'text="[^"]+"' | head -30
  fail "The debug screen's release search lists no Soulseek folder"
}
metric soulseek_releases_search_s "$searched"
# A folder's users can all be busy, and then the app says so and asks for another, as it should; the check does
# what a user would and taps the next folder, so only an app that plays none of them fails.
tried=
playing=
for attempt in 1 2 3 4; do
  row=
  for _ in 1 2 3 4 5; do
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null
    row="$(adb shell cat /sdcard/ui.xml | grep -oE 'text="Soulseek · [^"]+"' | sed 's/^text="//; s/"$//' \
      | grep -vxF -e "${tried:-none}" | head -1 || true)"
    [ -n "$row" ] && break
    adb shell input swipe 160 500 160 150 300
    sleep 2
  done
  [ -n "$row" ] || break
  tried="$tried$row"$'\n'
  echo "Attempt $attempt: $row"
  python3 "$here/tap.py" "$row" > /dev/null
  # A tap while the list still flings from the scroll only stops it: tap again once it settles, if still there.
  sleep 2
  python3 "$here/tap.py" "$row" > /dev/null || true
  tapped=$(date +%s)
  if await_tracks 150; then
    play_first_track 60 && playing=yes
  fi
  [ -n "$playing" ] && break
  grep -oE 'text="Ошибка[^"]*"' ui.xml || true
  # Back from the folder's tracks to the debug screen's results.
  adb shell input keyevent 4
  sleep 2
done
echo "METRIC soulseek_folder_attempts=$attempt" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
if [ -n "$playing" ]; then
  metric soulseek_folder_tap_to_sound_s "$tapped"
  sleep 6
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null
  position="$(adb shell cat /sdcard/ui.xml | grep -o 'content-desc="[0-9]*:[0-9]* / [^"]*"' | head -1)"
  echo "Position after 6 s: $position"
  if [ -z "$position" ] || echo "$position" | grep -q 'content-desc="0:0[0-2] /'; then playing=; fi
fi
if [ -z "$playing" ]; then
  adb exec-out screencap -p > screen-soulseek-folder.png
  echo "Texts on screen:"; adb shell cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | head -60
  fail "The Soulseek folder from the debug screen does not play"
fi
adb exec-out screencap -p > screen-soulseek-folder.png
adb shell pidof "$package" > /dev/null || fail "The app died while playing a Soulseek folder"
echo "::endgroup::"
