// Plays an HLS stream the way a Cast receiver does: Shaka Player (mux.js turning TS into MP4) in Chrome, from a
// page on another origin, so CORS, codecs and the playlist must all suit a real TV.
// Usage: MODULES=<node_modules with playwright-core, shaka-player, mux.js> node cast-receiver.js <m3u8 url> [delay s]
// Prints METRIC karaoke_cast_first_frame_s=<s> and exits 0 once 30 s played, else prints why and exits 1; also how
// long and how often the picture stood still on the way (a real TV showed its spinner mid-track, ilia 2026-12-01),
// and how far behind the live edge it plays: what the phone changes (the voice slider) is heard that much later.
// With a delay, it plays that far behind the live edge, as a TV with a bigger buffer does; the metrics then end
// in _far. The Haier cut out every 5-15 s (ilia 2026-12-05) while the default player here played clean.
const http = require("http");
const path = require("path");
const fs = require("fs");
const modules = process.env.MODULES;
const { chromium } = require(path.join(modules, "playwright-core"));
const files = {
  "/shaka.js": path.join(modules, "shaka-player/dist/shaka-player.compiled.js"),
  "/mux.js": path.join(modules, "mux.js/dist/mux.min.js"),
};
const page = `<video id="v" muted autoplay></video><script src="/mux.js"></script><script src="/shaka.js"></script>
<script>
const v = document.getElementById("v");
const player = new shaka.Player();
window.failure = null;
const delay = Number(new URLSearchParams(location.search).get("delay") || 0);
if (delay) player.configure({ manifest: { defaultPresentationDelay: delay } });
player.addEventListener("error", (e) => { window.failure = "shaka error " + e.detail.code + " " + JSON.stringify(e.detail.data).slice(0, 300); });
player.attach(v).then(() => player.load(new URLSearchParams(location.search).get("src")))
  .catch((e) => { window.failure = "load failed " + e.code + " " + JSON.stringify(e.data).slice(0, 300); });
</script>`;

// How far behind the newest segment the picture is: the segments between the last one fetched and the newest one
// in the playlist, plus what the player holds ahead of the picture, each segment as long as their mean EXTINF.
async function liveDelay(url, fetched, ahead) {
  const text = await fetch(url).then((r) => r.text()).catch(() => "");
  const first = Number((text.match(/#EXT-X-MEDIA-SEQUENCE:(\d+)/) || [])[1] || 0);
  const lengths = [...text.matchAll(/#EXTINF:([\d.]+)/g)].map((m) => Number(m[1]));
  if (!lengths.length || fetched < 0) return -1;
  const newest = first + lengths.length - 1;
  return (newest - fetched) * (lengths.reduce((a, b) => a + b) / lengths.length) + ahead;
}

const server = http.createServer((req, res) => {
  const file = files[req.url];
  if (file) return res.end(fs.readFileSync(file));
  res.setHeader("Content-Type", "text/html");
  res.end(page);
});

server.listen(0, "127.0.0.1", async () => {
  const browser = await chromium.launch({ channel: "chrome" });
  let code = 1;
  try {
    const tab = await browser.newPage();
    tab.on("console", (m) => m.type() === "error" && console.log("receiver console: " + m.text()));
    const started = Date.now();
    let first = null; // the first frame: when and at which stream time (a live stream starts near its end)
    let last = null; // the previous sample, to see the picture stand still
    let stallMs = 0;
    let stalls = 0;
    const delay = Number(process.argv[3] || 0);
    const suffix = delay ? "_far" : "";
    const lags = [];
    let fetched = -1; // the newest segment the player asked for
    tab.on("request", (r) => {
      const n = Number((r.url().match(/-(\d+)\.ts$/) || [])[1]);
      if (n >= 0) fetched = Math.max(fetched, n);
    });
    await tab.goto(`http://127.0.0.1:${server.address().port}/?src=${encodeURIComponent(process.argv[2])}&delay=${delay}`);
    for (let i = 0; i < 600; i++) {
      const s = await tab.evaluate(() => ({
        failure, t: v.currentTime, w: v.videoWidth, h: v.videoHeight,
        ahead: v.buffered.length ? v.buffered.end(v.buffered.length - 1) - v.currentTime : 0,
      }));
      // Shaka's seek range ends at the edge minus its own delay; the segments fetched tell where it really is.
      const lag = await liveDelay(process.argv[2], fetched, s.ahead);
      if (first && lag >= 0) lags.push(lag);
      if (s.failure) { console.log("Cast receiver: " + s.failure); break; }
      if (!first && s.w > 0 && s.t > 0) first = { at: Date.now(), t: s.t };
      if (first && last) {
        const stuck = s.t === last.t;
        if (stuck) stallMs += Date.now() - last.at;
        if (stuck && !last.stuck) stalls++;
      }
      if (first) last = { at: Date.now(), t: s.t, stuck: last && s.t === last.t };
      if (first && s.t - first.t >= 30) {
        console.log(`Cast receiver: played ${(s.t - first.t).toFixed(1)} s of ${s.w}x${s.h}`);
        const lag = lags.length ? lags.reduce((a, b) => a + b) / lags.length : 0;
        console.log(`METRIC karaoke_cast_first_frame_s${suffix}=${((first.at - started) / 1000).toFixed(1)}`);
        console.log(`METRIC karaoke_cast_stall_s${suffix}=${(stallMs / 1000).toFixed(1)}`);
        console.log(`METRIC karaoke_cast_stalls${suffix}=${stalls}`);
        console.log(`METRIC karaoke_cast_live_delay_s${suffix}=${lag.toFixed(1)}`);
        code = 0;
        break;
      }
      await tab.waitForTimeout(200);
    }
    if (code) {
      console.log(`Cast receiver: the stream did not play 30 s within two minutes; stood still ${(stallMs / 1000).toFixed(1)} s in ${stalls} stalls`);
      console.log(`METRIC karaoke_cast_stall_s${suffix}=${(stallMs / 1000).toFixed(1)}`);
      console.log(`METRIC karaoke_cast_stalls${suffix}=${stalls}`);
    }
  } finally {
    await browser.close();
    server.close();
  }
  process.exit(code);
});
