"""Chaos step 2: an impatient user on two local albums. Picks tracks, taps several in a row, opens the other album
while one plays, pauses, switches tabs, presses back and home, rotates, kills the app, in an order drawn from a seed.
After every step it checks what the user would notice: the app answers, the last track picked is the one that plays,
an unrelated step does not cut the playing track, and the position moves while the player says it plays.

Usage: chaos.py <seed>[,<seed>...] <steps per seed> <album A info hash> <album B info hash>. Prints METRIC lines; exits 1 on a broken check.
The tracks have distinct lengths, so the player bar's "played / length" names the one that plays.
"""
import random
import re
import statistics
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

PACKAGE = "io.github.ilevs.peerlude"
# make-test-torrent.py albums as chaos-monkey.sh builds them: title -> length on the player bar.
ALBUMS = {"A": ["Тишина", "Ветер", "Дождь"], "B": ["Гром", "Град"]}
LENGTH = {"Тишина": "1:00", "Ветер": "1:30", "Дождь": "2:00", "Гром": "1:10", "Град": "1:20"}
TABS = ["Мой вайб", "Поиск", "Библиотека"]
PICK_WAIT_S = 45
NEUTRAL_WAIT_S = 10
# A track ending on its own within this many seconds may hand over to the next one: not a cut.
END_SLACK_S = 12

seeds, steps, hashes = [int(s) for s in sys.argv[1].split(",")], int(sys.argv[2]), {"A": sys.argv[3], "B": sys.argv[4]}
rng = random.Random()
counts = {"crashes": 0, "anrs": 0, "stuck_ui": 0, "wrong_pick": 0, "no_sound": 0, "cut_tracks": 0, "stall_s": 0}
pick_times = []


def adb(*args, timeout=30):
    try:
        return subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout).stdout
    except subprocess.TimeoutExpired:
        return ""


def nodes():
    """The screen's nodes, or None when the screen does not dump within 15 s three times."""
    for _ in range(3):
        try:
            out = subprocess.run(["adb", "shell", "uiautomator dump /sdcard/ui.xml && cat /sdcard/ui.xml"],
                                 capture_output=True, text=True, timeout=15).stdout
            start = out.find("<?xml")
            if start >= 0:
                return list(ET.fromstring(out[start:]).iter("node"))
        except (subprocess.TimeoutExpired, ET.ParseError):
            pass
        time.sleep(1)
    return None


def label(node):
    return node.get("text", "") + node.get("content-desc", "")


def tap_node(node):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))


def tap(text, screen=None):
    node = next((n for n in (screen or nodes() or []) if label(n) == text), None)
    if node is not None:
        tap_node(node)
    return node is not None


def seconds(clock):
    m, s = clock.split(":")
    return int(m) * 60 + int(s)


def state(screen):
    """(playing, position s, length m:ss) from the player bar, or (False, None, None) without one."""
    playing = any(n.get("content-desc") == "Пауза" for n in screen)
    for n in screen:
        found = re.fullmatch(r"(\d+:\d\d) / (\d+:\d\d)", n.get("content-desc", ""))
        if found:
            return playing, seconds(found.group(1)), found.group(2)
    return playing, None, None


def track_rows(screen):
    return [n for n in screen if re.match(r"Трек \d+\. ", n.get("content-desc", ""))]


def title_of(row):
    """The known title the row names, or None for a row of another album."""
    return next((t for t in LENGTH if t in row.get("content-desc", "")), None)


def magnet(album, track=None):
    link = f"magnet:?xt=urn:btih:{hashes[album]}&x.pe=127.0.0.1:6882"
    return link + (f"&so={track}" if track is not None else "")


def view(link):
    adb("shell", f"am start -a android.intent.action.VIEW -p {PACKAGE} -d '{link}'")


def launch():
    adb("shell", "monkey", "-p", PACKAGE, "-c", "android.intent.category.LAUNCHER", "1")


def ensure_front():
    """Back or home leaves the app; the user opens it again from the launcher, as the next step needs it."""
    if f"{PACKAGE}/" not in adb("shell", "dumpsys window | grep mCurrentFocus"):
        launch()
        time.sleep(2)


def open_album(album):
    view(magnet(album))
    for _ in range(20):
        time.sleep(1)
        screen = nodes() or []
        rows = track_rows(screen)
        if rows and title_of(rows[0]) in ALBUMS[album]:
            return screen
    return nodes() or []


# Actions: each returns what must hold after it: ("pick", title), ("neutral",), ("paused",), ("playing",),
# ("any",) or ("reset",).
def act_pick():
    screen = nodes() or []
    rows = track_rows(screen)
    if not rows:
        rows = track_rows(open_album(rng.choice("AB")))
    if not rows:
        return ("neutral",)
    row = rng.choice(rows)
    tap_node(row)
    return ("pick", title_of(row)) if title_of(row) else ("any",)


def act_burst():
    screen = nodes() or []
    rows = track_rows(screen) or track_rows(open_album(rng.choice("AB")))
    if not rows:
        return ("neutral",)
    last = None
    for _ in range(rng.randint(2, 4)):
        last = rng.choice(rows)
        tap_node(last)
        time.sleep(rng.uniform(0.05, 0.4))
    return ("pick", title_of(last)) if title_of(last) else ("any",)


def act_open_other_album():
    view(magnet(rng.choice("AB")))
    return ("neutral",)


def act_shared_link():
    album = rng.choice("AB")
    index = rng.randrange(len(ALBUMS[album]))
    view(magnet(album, index))
    return ("pick", ALBUMS[album][index])


def act_pause_play():
    screen = nodes() or []
    if tap("Пауза", screen):
        return ("paused",)
    if tap("Играть", screen):
        return ("playing",)
    return ("neutral",)


def act_tab():
    tap(rng.choice(TABS))
    return ("neutral",)


def act_back():
    adb("shell", "input", "keyevent", "4")
    return ("neutral",)


def act_home():
    adb("shell", "input", "keyevent", "3")
    time.sleep(rng.uniform(0.2, 5))
    launch()
    return ("neutral",)


def act_rotate():
    adb("shell", "settings", "put", "system", "user_rotation", str(rng.choice([0, 1])))
    return ("neutral",)


def act_player():
    if not tap("Открыть плеер"):
        return ("neutral",)
    time.sleep(rng.uniform(0.1, 2))
    if rng.random() < 0.6 and tap(rng.choice(["Следующий трек", "Предыдущий трек"])):
        time.sleep(rng.uniform(0.1, 1))
        tap("Свернуть плеер")
        return ("any",)
    tap("Свернуть плеер")
    return ("neutral",)


def act_kill():
    adb("shell", "am", "force-stop", PACKAGE)
    time.sleep(rng.uniform(0.2, 3))
    launch()
    return ("reset",)


ACTIONS = [(act_pick, 22), (act_burst, 10), (act_open_other_album, 10), (act_shared_link, 6), (act_pause_play, 10),
           (act_tab, 14), (act_back, 8), (act_home, 6), (act_rotate, 6), (act_player, 6), (act_kill, 2)]


def crash_counts():
    text = adb("logcat", "-d", "-b", "crash,main,system")
    return len(re.findall(f"Process: {re.escape(PACKAGE)}, PID", text)), text.count(f"ANR in {PACKAGE}")


def wait_for(predicate, limit):
    """The first screen state that satisfies predicate within limit seconds, else the last one; and whether it did."""
    deadline = time.time() + limit
    last = (False, None, None)
    while True:
        screen = nodes()
        if screen is None:
            return None, False
        last = state(screen)
        if predicate(*last):
            return last, True
        if time.time() > deadline:
            return last, False
        time.sleep(1)


def check(expect, before, started):
    """Counts the broken checks for one step; returns a description of what broke, or None."""
    ensure_front()
    kind = expect[0]
    if kind == "pick":
        want = LENGTH[expect[1]]
        got, ok = wait_for(lambda playing, pos, length: playing and length == want, PICK_WAIT_S)
        if got is None:
            counts["stuck_ui"] += 1
            return "the screen does not answer"
        if ok:
            pick_times.append(time.time() - started)
        elif got[0] and got[2] in LENGTH.values():
            counts["wrong_pick"] += 1
            return f"picked «{expect[1]}» ({want}), another track plays ({got[2]})"
        else:
            counts["no_sound"] += 1
            return f"picked «{expect[1]}», no sound in {PICK_WAIT_S} s"
    elif kind == "neutral" and before[0] and before[2]:
        playing, pos, length = before

        def kept(now_playing, now_pos, now_length):
            if not now_playing:
                return False
            if now_length == length:
                return now_pos is not None and now_pos >= pos
            return pos >= seconds(length) - END_SLACK_S

        got, ok = wait_for(kept, NEUTRAL_WAIT_S)
        if got is None:
            counts["stuck_ui"] += 1
            return "the screen does not answer"
        if not ok:
            counts["cut_tracks"] += 1
            return f"the track playing at {pos} s of {length} was cut: now playing={got[0]} at {got[1]} of {got[2]}"
    elif kind in ("paused", "playing"):
        want = kind == "playing"
        got, ok = wait_for(lambda playing, pos, length: playing == want, 20)
        if got is None:
            counts["stuck_ui"] += 1
            return "the screen does not answer"
        if not ok:
            counts["no_sound" if want else "cut_tracks"] += 1
            return f"the bar did not turn to {kind}"
    elif kind == "any":
        got, ok = wait_for(lambda playing, pos, length: playing, 30)
        if got is None:
            counts["stuck_ui"] += 1
            return "the screen does not answer"
        if not ok:
            counts["no_sound"] += 1
            return "next or previous track gave no sound"
    elif nodes() is None:
        counts["stuck_ui"] += 1
        return "the screen does not answer"
    return None


def stall():
    """Seconds the bar says it plays while the position stands still, sampled over 4 s."""
    first = nodes()
    time.sleep(4)
    second = nodes()
    if not first or not second:
        return 0
    a, b = state(first), state(second)
    if a[0] and b[0] and a[2] == b[2] and a[1] is not None and a[1] == b[1] and a[1] < seconds(a[2]) - 2:
        return 4
    return 0


def run(seed):
    """Plays [steps] steps drawn from [seed]; returns the steps whose checks broke."""
    rng.seed(seed)
    adb("shell", "am", "force-stop", PACKAGE)
    launch()
    time.sleep(5)
    tap("Пропустить")
    # The Soulseek login that follows the taste poll on the first launch.
    time.sleep(1)
    tap("Пропустить")
    crashes0, anrs0 = crash_counts()
    broken = []
    for step in range(1, steps + 1):
        screen = nodes() or []
        before = state(screen)
        action, = rng.choices([a for a, _ in ACTIONS], [w for _, w in ACTIONS])
        started = time.time()
        expect = action()
        time.sleep(rng.uniform(0.05, 1.5))
        problem = check(expect, before, started)
        if expect[0] != "reset":
            counts["stall_s"] += stall()
        crashes, anrs = crash_counts()
        if crashes > crashes0 or anrs > anrs0:
            counts["crashes"] += crashes - crashes0
            counts["anrs"] += anrs - anrs0
            problem = (problem + "; " if problem else "") + f"{crashes - crashes0} crashes, {anrs - anrs0} ANRs"
        # The log buffer rotates: count only what is new since the last step.
        crashes0, anrs0 = crashes, anrs
        entry = f"{seed}:{step:<3d} {action.__name__[4:]:18s} expect={'/'.join(expect)} before={before}"
        print(entry + (f"  BROKEN: {problem}" if problem else ""), flush=True)
        if problem:
            broken.append(step)
            print(f"::error::Chaos seed {seed}, step {step} ({action.__name__[4:]}): {problem}")
            adb("shell", "screencap", "-p", "/sdcard/chaos.png")
            adb("pull", "/sdcard/chaos.png", f"screen-chaos-{seed}-{step}.png")
            print(adb("logcat", "-d", "-s", "peerlude:I", "AndroidRuntime:E")[-3000:])
    if broken:
        print(f"Replay: python3 .github/scripts/chaos.py {seed} {max(broken)} <hash A> <hash B> (steps {broken} broke)")
    return broken


def main():
    for seed in seeds:
        print(f"::group::Chaos user, seed {seed}")
        run(seed)
        print("::endgroup::")
    adb("shell", "settings", "put", "system", "user_rotation", "0")
    for name, value in counts.items():
        print(f"METRIC chaos_user_{name}={value}")
    if pick_times:
        print(f"METRIC chaos_pick_to_sound_median_s={statistics.median(pick_times):.1f}")
        print(f"METRIC chaos_pick_to_sound_max_s={max(pick_times):.1f}")
    hard = ("crashes", "anrs", "stuck_ui", "wrong_pick", "no_sound", "cut_tracks")
    return 1 if any(counts[k] for k in hard) else 0


if __name__ == "__main__":
    sys.exit(main())
