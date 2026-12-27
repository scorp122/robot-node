// Browser test of the web ground station against the dev server + ArduPilot SITL.
// Usage: NODE_PATH=<dir with playwright> node ui_test.js http://127.0.0.1:8780 OUT_DIR [--fly]
// Takes screenshots at desktop and phone sizes; with --fly also arms, takes off, flies with the
// on-screen stick, checks the page-loss failsafe and the emergency stop.
const { chromium } = require("playwright");
const fs = require("fs");
const path = require("path");

const base = process.argv[2] || "http://127.0.0.1:8780";
const out = process.argv[3] || "shots";
const fly = process.argv.includes("--fly");
fs.mkdirSync(out, { recursive: true });
const results = [];
function check(name, ok, detail) {
  results.push([name, !!ok]);
  console.log((ok ? "PASS " : "FAIL ") + name + (ok || detail === undefined ? "" : " -- " + JSON.stringify(detail)));
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function status(page) {
  return page.evaluate(async () => (await fetch("/api/status")).json());
}
async function waitFor(fn, ms, step = 250) {
  const end = Date.now() + ms;
  while (Date.now() < end) {
    try { if (await fn()) return true; } catch (e) { /* retry */ }
    await sleep(step);
  }
  return false;
}
async function hold(page, selector, ms) {
  const box = await page.locator(selector).boundingBox();
  await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
  await page.mouse.down();
  await sleep(ms);
  await page.mouse.up();
}

(async () => {
  const browser = await chromium.launch({ executablePath: process.env.CHROMIUM_PATH || undefined, args: ["--no-sandbox"] });
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: "light" });
  const page = await ctx.newPage();
  const errors = [];
  page.on("pageerror", (e) => errors.push(String(e)));
  // 409 = a command the node or vehicle refused (e.g. arming before the EKF is ready): the page shows the
  // reason, the browser logs the status. Anything else in the console counts as an error.
  page.on("console", (m) => {
    if (m.type() === "error" && !/status of 409/.test(m.text())) errors.push(m.text());
  });
  page.on("response", async (r) => {
    if (r.status() === 409) {
      try { console.log("note: refused " + r.url().replace(base, "") + ": " + (await r.json()).message); } catch (e) { /* body gone */ }
    }
  });
  await page.goto(base + "/");
  check("page loads", await page.locator("#robotName").textContent() !== null);
  check("telemetry arrives", await waitFor(async () => (await page.locator("#annLink").getAttribute("data-s")) === "ok", 8000));
  check("flight controller shown", await waitFor(async () => (await page.locator("#annFc").getAttribute("data-s")) === "ok", 30000),
    await page.locator("#annFc").textContent());
  check("lens buttons from status", (await page.locator("#lenses button").count()) === 4);
  check("video element streams", await waitFor(async () => page.evaluate(() => document.getElementById("video").naturalWidth > 0), 8000));
  await page.screenshot({ path: path.join(out, "desktop-day-viewing.png") });

  // take control, sticks on
  await page.click("#controlBtn");
  check("take control", await waitFor(async () => (await page.locator("#controlBox").getAttribute("data-s")) === "mine", 5000));
  await page.check("#sticksToggle");
  check("sticks visible", await page.locator("#sticks").isVisible());
  // a second browser sees "Controlled by"
  const ctx2 = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  const viewer = await ctx2.newPage();
  await viewer.goto(base + "/");
  check("second page sees who has control", await waitFor(async () => (await viewer.locator("#controlText").textContent()).startsWith("Controlled by"), 6000),
    await viewer.locator("#controlText").textContent());
  check("second page cannot arm (buttons disabled)", await viewer.locator("#armBtn").isDisabled());
  await viewer.screenshot({ path: path.join(out, "desktop-viewer.png") });
  await ctx2.close();

  if (fly) {
    // wait for GPS + EKF, then take off with a long press
    check("GPS fix", await waitFor(async () => {
      const s = await status(page);
      return s.flight.vehicle.gps.fix >= 3 && s.flight.vehicle.home.lat !== null;
    }, 90000));
    await sleep(8000);
    // short press must not take off
    await hold(page, "#takeoffBtn", 200);
    await sleep(1500);
    check("short press does nothing", !(await status(page)).flight.vehicle.armed);
    let up = false;
    for (let i = 0; i < 12 && !up; i++) {
      await hold(page, "#takeoffBtn", 1100);
      up = await waitFor(async () => (await status(page)).flight.vehicle.pos.alt > 3, 15000);
      if (!up) await sleep(4000);
    }
    check("hold-to-confirm take-off climbs", up, (await status(page)).flight.vehicle.messages.slice(-4));
    await waitFor(async () => (await status(page)).flight.vehicle.pos.alt > 4.5, 20000);
    await page.screenshot({ path: path.join(out, "desktop-day-flying.png") });
    // switch to LOITER via the hint button / mode menu, then push the right stick forward
    await page.selectOption("#modeSel", "LOITER");
    check("mode menu switches mode", await waitFor(async () => (await status(page)).flight.vehicle.mode === "LOITER", 5000));
    const pad = await page.locator("#padR").boundingBox();
    const cx = pad.x + pad.width / 2, cy = pad.y + pad.height / 2;
    await page.mouse.move(cx, cy);
    await page.mouse.down();
    await page.mouse.move(cx, cy - pad.height * 0.4, { steps: 5 });
    let maxSpeed = 0;
    await waitFor(async () => { maxSpeed = Math.max(maxSpeed, (await status(page)).flight.vehicle.ground_speed || 0); return false; }, 5000, 300);
    await page.screenshot({ path: path.join(out, "desktop-stick-forward.png") });
    await page.mouse.up();
    check("dragging the right stick flies forward", maxSpeed > 1.5, maxSpeed);
    check("releasing the stick stops", await waitFor(async () => (await status(page)).flight.vehicle.ground_speed < 0.6, 12000));
    // night theme + phone layouts while flying
    await page.click("#themeBtn");
    await sleep(600);
    await page.screenshot({ path: path.join(out, "desktop-night-flying.png") });
    await page.click("#themeBtn");
  }

  // phone portrait and landscape (touch devices)
  for (const [name, vp] of [["phone-portrait", { width: 393, height: 852 }], ["phone-landscape", { width: 852, height: 393 }]]) {
    const pc = await browser.newContext({ viewport: vp, isMobile: true, hasTouch: true, deviceScaleFactor: 2, colorScheme: "dark" });
    const pp = await pc.newPage();
    await pp.goto(base + "/");
    await waitFor(async () => (await pp.locator("#annFc").getAttribute("data-s")) === "ok", 10000);
    await pp.evaluate(() => { const t = document.getElementById("sticksToggle"); t.checked = true; t.dispatchEvent(new Event("change")); });
    await sleep(1200);
    await pp.screenshot({ path: path.join(out, name + ".png") });
    if (name === "phone-portrait") await pp.screenshot({ path: path.join(out, name + "-full.png"), fullPage: true });
    await pc.close();
  }

  if (fly) {
    // page-loss failsafe: close the controlling page, watch from another
    await page.evaluate(() => fetch("/api/cmd", { method: "POST", body: "FAILSAFE_AUTO_3", headers: { "X-Lease": sessionStorage.getItem("rn.lease") } }));
    const watcher = await (await browser.newContext()).newPage();
    await watcher.goto(base + "/health");
    await ctx.close();
    const t0 = Date.now();
    const rtl = await waitFor(async () => (await status(watcher)).flight.vehicle.mode === "RTL", 9000, 200);
    check("closing the controlling page triggers RTL after ~3 s", rtl && Date.now() - t0 > 2500, Date.now() - t0);
    // emergency stop from a fresh page (no control needed)
    const p3c = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const p3 = await p3c.newPage();
    await p3.goto(base + "/");
    await waitFor(async () => !(await p3.locator("#estopBtn").isDisabled()), 8000);
    await hold(p3, "#estopBtn", 900);
    check("emergency stop asks for confirmation", await waitFor(async () => p3.locator("#killDlg").isVisible(), 2000));
    await p3.screenshot({ path: path.join(out, "desktop-estop-dialog.png") });
    await p3.click("#killConfirm");
    check("emergency stop disarms", await waitFor(async () => !(await status(p3)).flight.vehicle.armed, 4000));
    await p3c.close();
  }
  check("no JavaScript errors", errors.length === 0, errors.slice(0, 5));
  await browser.close();
  const failed = results.filter((r) => !r[1]).map((r) => r[0]);
  console.log("RESULT: " + (results.length - failed.length) + "/" + results.length + " passed" + (failed.length ? "; FAILED: " + failed.join(", ") : ""));
  process.exit(failed.length ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(2); });
