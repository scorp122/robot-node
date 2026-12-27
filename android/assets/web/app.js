/* Robot Node web ground station. Served by the phone on the robot; works offline, no libraries.
   Telemetry arrives as server-sent events (/api/events). While you have control, the page sends
   its sticks 10 times a second (/api/control); that is also the heartbeat the phone's failsafe
   watches. */
"use strict";
(function () {
  var $ = function (id) { return document.getElementById(id); };
  function storeGet(area, k, d) { try { var v = window[area].getItem("rn." + k); return v === null ? d : v; } catch (e) { return d; } }
  function storeSet(area, k, v) { try { if (v === null) window[area].removeItem("rn." + k); else window[area].setItem("rn." + k, v); } catch (e) { /* private mode */ } }

  var params = new URLSearchParams(location.search);
  if (params.get("token")) {
    storeSet("localStorage", "token", params.get("token"));
    params.delete("token");
    history.replaceState(null, "", location.pathname + (params.toString() ? "?" + params : ""));
  }

  var S = {
    token: storeGet("localStorage", "token", ""),
    lease: storeGet("sessionStorage", "lease", ""),
    status: null,
    connected: false,
    lastEvent: 0,
    lastMsgId: 0,
    shownProblem: "",
    sens: Number(storeGet("localStorage", "sens", "50")) / 100,
    sticksOn: storeGet("localStorage", "sticks", "0") === "1",
    hudOn: storeGet("localStorage", "hud", "1") === "1",
    videoOn: true,
    touch: { L: null, R: null },
    keys: {},
    pad: null,
    rcBusy: false,
    zoomDragging: false,
    lastFailsafe: null
  };

  // ------------------------------------------------------------------ server calls
  function withToken(path, extra) {
    var u = new URL(path, location.href);
    if (S.token) u.searchParams.set("token", S.token);
    if (extra) Object.keys(extra).forEach(function (k) { u.searchParams.set(k, extra[k]); });
    return u.toString();
  }

  function post(path, body, type) {
    return fetch(path, {
      method: "POST",
      headers: { "Content-Type": type, "X-Auth-Token": S.token, "X-Lease": S.lease },
      body: body,
      cache: "no-store"
    }).then(function (r) {
      if (r.status === 401) askToken();
      return r.json().catch(function () { return { ok: false, message: "HTTP " + r.status }; });
    }, function () {
      return { ok: false, message: "No connection to the robot phone" };
    });
  }

  function cmd(text, quiet) {
    return post("api/cmd", text, "text/plain;charset=utf-8").then(function (res) {
      if (!quiet || !res.ok) note(res.message || (res.ok ? "Done" : "Failed"), res.ok ? "me" : "warn");
      return res;
    });
  }

  function control(fields) {
    return post("api/control", new URLSearchParams(fields).toString(), "application/x-www-form-urlencoded");
  }

  // ------------------------------------------------------------------ telemetry
  var es = null;
  function connectEvents() {
    if (es) es.close();
    es = new EventSource(withToken("api/events", S.lease ? { lease: S.lease } : null));
    es.onmessage = function (e) {
      S.lastEvent = Date.now();
      if (!S.connected) { S.connected = true; }
      var s;
      try { s = JSON.parse(e.data); } catch (err) { return; }
      render(s);
    };
    es.onerror = function () {
      if (es.readyState === 2) checkAuth();
    };
  }

  setInterval(function () {
    var alive = Date.now() - S.lastEvent < 3000;
    if (alive !== S.connected) { S.connected = alive; if (S.status) render(S.status); }
    if (!alive && es && es.readyState === 2) connectEvents();
  }, 1000);

  function checkAuth() {
    fetch("health", { cache: "no-store" }).then(function (r) { return r.json(); }).then(function (h) {
      if (!h.token_required) return setTimeout(connectEvents, 1500);
      return fetch(withToken("api/status"), { cache: "no-store" }).then(function (r) {
        if (r.status === 401) askToken(); else setTimeout(connectEvents, 1500);
      });
    }, function () { setTimeout(connectEvents, 2000); });
  }

  function askToken() {
    var d = $("tokenDlg");
    if (d.open) return;
    $("tokenInput").value = "";
    d.showModal();
  }
  $("tokenForm").addEventListener("submit", function () {
    S.token = $("tokenInput").value.trim();
    storeSet("localStorage", "token", S.token);
    setTimeout(function () { connectEvents(); startVideo(); }, 50);
  });

  // ------------------------------------------------------------------ rendering
  function fmt(v, digits, unit) {
    if (v === null || v === undefined || isNaN(v)) return "–";
    return Number(v).toFixed(digits) + (unit ? " " + unit : "");
  }
  function dist(m) {
    if (m === null || m === undefined || isNaN(m)) return "–";
    return m >= 1000 ? (m / 1000).toFixed(m >= 10000 ? 0 : 1) + " km" : Math.round(m) + " m";
  }
  function setAnn(id, state, text) {
    var el = $(id);
    el.dataset.s = state;
    el.textContent = text;
  }
  function vehicleName(v) {
    var k = v.kind === "vehicle" ? "vehicle" : v.kind;
    return (v.autopilot ? v.autopilot + " " : "") + k;
  }

  function render(s) {
    S.status = s;
    var node = s.node || {};
    var fl = s.flight || { enabled: false };
    var v = fl.enabled ? fl.vehicle : null;
    var ctl = fl.enabled ? fl.control : null;
    var vok = !!(v && v.connected);
    var mine = !!(ctl && ctl.mine);
    if (ctl) S.lastFailsafe = { action: ctl.failsafe_resolved, seconds: ctl.failsafe_seconds };

    $("robotName").textContent = node.id || "Robot Node";
    document.title = (node.id || "Robot") + " · ground station";

    // annunciators
    setAnn("annLink", S.connected ? "ok" : "warn", S.connected ? "Phone" : "Phone lost");
    if (!fl.enabled) setAnn("annFc", "off", "No flight controller");
    else if (vok) setAnn("annFc", "ok", vehicleName(v));
    else setAnn("annFc", "caution", fl.link && fl.link.state === "open" ? "No heartbeat" : "Flight controller offline");
    if (vok) {
      var g = v.gps;
      var gs = g.fix >= 3 ? (g.sats >= 6 || g.sats < 0 ? "ok" : "caution") : (g.fix === 2 ? "caution" : "warn");
      setAnn("annGps", gs, "GPS " + g.fix_name + (g.sats >= 0 ? ", " + g.sats + " sats" : ""));
      var b = v.battery;
      if (b.pct >= 0) setAnn("annBat", b.pct > 40 ? "ok" : b.pct > 20 ? "caution" : "warn", "Battery " + b.pct + "%");
      else if (b.v !== null) setAnn("annBat", "ok", "Battery " + fmt(b.v, 1, "V"));
      else setAnn("annBat", "off", "Battery");
    } else {
      setAnn("annGps", "off", "GPS");
      setAnn("annBat", "off", "Battery");
    }

    renderControl(fl, v, ctl, vok, mine);
    renderSticks(v, vok, mine);
    renderCamera(s);
    renderMessages(v);
    renderBanner(fl, v, vok, mine);
    if (s.problem && s.problem !== S.shownProblem) { S.shownProblem = s.problem; note(s.problem, "caution"); }
  }

  function renderControl(fl, v, ctl, vok, mine) {
    var box = $("controlBox");
    var btn = $("controlBtn");
    var txt = $("controlText");
    if (!fl.enabled) {
      box.dataset.s = "view";
      txt.textContent = "No flight controller is set up in the Robot Node app.";
      btn.hidden = true;
    } else if (mine) {
      box.dataset.s = "mine";
      txt.textContent = "You have control";
      btn.hidden = false;
      btn.textContent = "Release control";
    } else if (ctl && ctl.held) {
      box.dataset.s = "other";
      txt.textContent = "Controlled by " + ctl.owner;
      btn.hidden = false;
      btn.textContent = "Take over";
    } else {
      box.dataset.s = "view";
      txt.textContent = "Viewing only";
      btn.hidden = false;
      btn.textContent = "Take control";
    }
    if (!mine && S.lease && ctl && !ctl.held) dropLease(null);

    var armed = !!(v && v.armed);
    var tag = $("armedTag");
    tag.dataset.s = !vok ? "off" : armed ? "armed" : "disarmed";
    tag.textContent = !vok ? "No vehicle" : armed ? "Armed" : "Disarmed";
    $("estopBtn").disabled = !(vok && armed);

    var sel = $("modeSel");
    if (vok) {
      var modes = v.modes.slice();
      if (v.mode && modes.indexOf(v.mode) < 0) modes.unshift(v.mode);
      var key = modes.join(",");
      if (sel.dataset.key !== key) {
        sel.innerHTML = "";
        modes.forEach(function (m) {
          var o = document.createElement("option");
          o.value = m;
          o.textContent = m + (v.stick_modes.indexOf(m) >= 0 ? "  (sticks)" : "");
          sel.appendChild(o);
        });
        sel.dataset.key = key;
      }
      if (document.activeElement !== sel) sel.value = v.mode;
    } else {
      sel.innerHTML = "<option>–</option>";
      sel.dataset.key = "";
    }
    sel.disabled = !(vok && mine);

    var can = vok && mine;
    var armBtn = $("armBtn");
    armBtn.dataset.cmd = armed ? "DISARM" : "ARM";
    armBtn.querySelector(".txt").textContent = armed ? "Disarm" : "Arm";
    armBtn.disabled = !can;
    var flying = v && (v.landed === "in_air" || v.landed === "taking_off");
    $("takeoffBox").hidden = !!(v && !v.can_takeoff);
    $("takeoffBtn").disabled = !(can && v.can_takeoff && !flying);
    $("takeoffAlt").disabled = $("takeoffBtn").disabled;
    $("landBtn").hidden = !!(v && !v.can_land);
    $("landBtn").disabled = !(can && v.can_land);
    $("rtlBtn").disabled = !can;
    $("holdBtn").disabled = !can;
    $("holdBtn").querySelector(".txt").textContent = v && v.kind === "rover" ? "Stop (hold)" : "Hold position";
    $("actionTip").textContent = !fl.enabled ? "Connect a flight controller to the phone to fly from here."
      : !mine ? "Take control to use these buttons." : !vok ? "Waiting for the flight controller." : "Press and hold a button until it fills to confirm.";

    // readouts
    if (vok) {
      $("rAlt").textContent = fmt(v.pos.alt, 1, "m");
      $("rSpd").textContent = fmt(v.ground_speed, 1, "m/s");
      $("rClimb").textContent = v.climb === null ? "–" : (v.climb > 0 ? "+" : "") + fmt(v.climb, 1, "m/s");
      $("rHdg").textContent = v.heading >= 0 ? v.heading + "°" : "–";
      $("rHome").textContent = dist(v.home.dist);
      var b = v.battery;
      $("rBat").innerHTML = b.v === null ? "–" : fmt(b.v, 1, "V") + (b.pct >= 0 ? " <small>" + b.pct + "%</small>" : "");
    } else {
      ["rAlt", "rSpd", "rClimb", "rHdg", "rHome", "rBat"].forEach(function (id) { $(id).textContent = "–"; });
    }
  }

  var FINE = window.matchMedia && matchMedia("(pointer: fine)").matches;
  function renderSticks(v, vok, mine) {
    var sec = $("sticks");
    sec.hidden = !S.sticksOn;
    $("sticksToggle").checked = S.sticksOn;
    if (!S.sticksOn) return;
    var ground = v && (v.kind === "rover" || v.kind === "boat");
    $("padL").hidden = !!ground;
    $("padRLabel").textContent = ground ? "Drive and steer" : "Move";
    var usable = vok && mine;
    $("padL").dataset.off = usable ? "0" : "1";
    $("padR").dataset.off = usable ? "0" : "1";
    var hint = $("sticksHint");
    var html = "";
    if (!mine) html = "Take control to use the sticks.";
    else if (!vok) html = "Waiting for the flight controller.";
    else if (!v.sticks_ok) {
      var first = v.stick_modes[0];
      html = "The sticks do nothing in " + v.mode + ". They work in " + v.stick_modes.join(", ") + "." +
        (first ? '<br><button type="button" class="quiet" data-mode="' + first + '">Switch to ' + first + "</button>" : "");
    } else if (!v.armed) html = ground ? "Arm to drive." : "Arm first. Push the left stick up to climb, or use Take off.";
    else if (FINE) html = ground ? "Keys: W and S drive, A and D steer." : "Keys: W A S D move, Q and E turn, R and F up and down.";
    if (hint.dataset.html !== html) { hint.innerHTML = html; hint.dataset.html = html; }
  }
  $("sticksHint").addEventListener("click", function (e) {
    var m = e.target.getAttribute && e.target.getAttribute("data-mode");
    if (m) cmd("MODE_" + m);
  });

  function renderCamera(s) {
    var cam = s.camera || {};
    var det = s.detection || {};
    var video = s.video || {};
    var box = $("lenses");
    var presets = cam.presets || [];
    var key = presets.map(function (p) { return p.index + p.label + p.available; }).join("|");
    if (box.dataset.key !== key) {
      box.innerHTML = "";
      presets.forEach(function (p) {
        var b = document.createElement("button");
        b.type = "button";
        b.textContent = p.label;
        b.title = p.available ? p.name : (p.note || "Not available on this phone");
        b.dataset.index = p.index;
        b.disabled = !p.available;
        box.appendChild(b);
      });
      box.dataset.key = key;
    }
    Array.prototype.forEach.call(box.children, function (b) {
      b.setAttribute("aria-pressed", String(Number(b.dataset.index) === cam.active));
    });
    var z = $("zoom");
    if (cam.zoom_min && cam.zoom_max && cam.zoom_max > cam.zoom_min) {
      z.disabled = false;
      z.dataset.min = cam.zoom_min;
      z.dataset.max = cam.zoom_max;
      if (!S.zoomDragging) {
        z.value = String(Math.round(1000 * Math.log(cam.zoom / cam.zoom_min) / Math.log(cam.zoom_max / cam.zoom_min)));
        $("zoomOut").textContent = zoomText(cam.zoom);
      }
    } else {
      z.disabled = true;
    }
    $("lensInUse").textContent = cam.lens ? "Lens in use: " + cam.lens : "";
    var dt = $("detToggle");
    dt.disabled = !det.available;
    if (document.activeElement !== dt) dt.checked = !!det.enabled;
    document.querySelectorAll(".seg button").forEach(function (b) {
      b.setAttribute("aria-pressed", String(Number(b.dataset.fps) === Math.round(video.target_fps)));
    });
    var list = $("objects");
    var objs = det.enabled ? (det.objects || []).slice(0, 8) : [];
    var okey = objs.map(function (o) { return o.label + Math.round(o.conf * 100); }).join(",") + det.enabled;
    if (list.dataset.key !== okey) {
      list.innerHTML = "";
      objs.forEach(function (o) {
        var li = document.createElement("li");
        li.textContent = o.label;
        var b = document.createElement("b");
        b.textContent = Math.round(o.conf * 100) + "%";
        li.appendChild(b);
        list.appendChild(li);
      });
      list.dataset.key = okey;
    }
    var noteEl = $("videoNote");
    if (!S.videoOn) { noteEl.hidden = false; noteEl.textContent = "Video paused"; }
    else if (cam.state && cam.state !== "running") { noteEl.hidden = false; noteEl.textContent = "Camera: " + cam.state; }
    else if (noteEl.dataset.err !== "1") noteEl.hidden = true;
  }

  function zoomText(z) {
    return (z < 10 ? Number(z).toFixed(z < 1 ? 2 : 1) : Math.round(z)).toString().replace(/\.0$/, "") + "x";
  }

  var SEV = function (sev) { return sev <= 3 ? "warn" : sev === 4 ? "caution" : "info"; };
  function addMessage(text, sevClass, t) {
    var ol = $("messages");
    var li = document.createElement("li");
    li.dataset.sev = sevClass;
    var time = document.createElement("time");
    var d = t ? new Date(t) : new Date();
    time.textContent = d.toTimeString().slice(0, 8);
    var span = document.createElement("span");
    span.textContent = text;
    li.appendChild(time);
    li.appendChild(span);
    ol.insertBefore(li, ol.firstChild);
    while (ol.children.length > 80) ol.removeChild(ol.lastChild);
  }
  function note(text, sevClass) { addMessage(text, sevClass || "me"); }

  function renderMessages(v) {
    if (!v || !v.messages || !v.messages.length) return;
    var maxId = v.messages[v.messages.length - 1].id;
    if (maxId < S.lastMsgId) S.lastMsgId = 0;   // the phone app restarted
    var initial = S.lastMsgId === 0;            // history from before this page opened: list it, don't alarm
    v.messages.forEach(function (m) {
      if (m.id > S.lastMsgId) {
        addMessage(m.text, m.src === "app" && m.sev >= 5 ? "info" : SEV(m.sev), m.t);
        if (m.sev <= 2 && !initial) S.alert = { text: m.text, until: Date.now() + 15000 };
      }
    });
    S.lastMsgId = maxId;
  }

  function renderBanner(fl, v, vok, mine) {
    var el = $("banner");
    var text = "";
    var level = "warn";
    if (!S.connected) {
      text = "No connection to the robot phone.";
      if (S.lease && S.lastFailsafe && S.lastFailsafe.action !== "NONE")
        text += " If the vehicle is armed, it will " + actionWords(S.lastFailsafe.action) + " after " + S.lastFailsafe.seconds + " s.";
    } else if (S.alert && S.alert.until > Date.now()) {
      text = S.alert.text;
    } else if (fl.enabled && mine && !vok) {
      text = "No heartbeat from the flight controller.";
      level = "caution";
    }
    el.hidden = !text;
    el.dataset.s = level;
    if (el.textContent !== text) el.textContent = text;
  }
  function actionWords(a) {
    return { RTL: "return home", LAND: "land", HOLD: "hold position", AUTO: "return home" }[a] || a.toLowerCase();
  }

  // ------------------------------------------------------------------ control and heartbeat
  function deviceName() {
    var ua = navigator.userAgent;
    var browser = /Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome" : /Safari\//.test(ua) ? "Safari" : "Browser";
    var os = /Android/.test(ua) ? "Android" : /iPhone|iPad/.test(ua) ? "iOS" : /Windows/.test(ua) ? "Windows" : /Mac OS X/.test(ua) ? "Mac" : /Linux/.test(ua) ? "Linux" : "";
    return browser + (os ? " on " + os : "");
  }

  function takeLease(lease) {
    S.lease = lease;
    storeSet("sessionStorage", "lease", lease);
    connectEvents();
  }
  function dropLease(message) {
    S.lease = "";
    storeSet("sessionStorage", "lease", null);
    if (message) note(message, "caution");
    connectEvents();
  }

  $("controlBtn").addEventListener("click", function () {
    var ctl = S.status && S.status.flight && S.status.flight.control;
    if (ctl && ctl.mine) {
      control({ action: "release", lease: S.lease }).then(function (r) {
        note(r.message || "Control released", "me");
        dropLease(null);
      });
      return;
    }
    control({ action: "take", who: deviceName() }).then(function (r) {
      if (r.ok) { takeLease(r.lease); note("You have control", "me"); return; }
      if (r.control && r.control.held) {
        $("takeoverText").textContent = r.control.owner + " has control. Taking over hands control to this page, and the other station can no longer fly.";
        $("takeoverDlg").showModal();
      } else note(r.message, "warn");
    });
  });
  $("takeoverDlg").addEventListener("close", function () {
    if ($("takeoverDlg").returnValue !== "take") return;
    control({ action: "take", who: deviceName(), force: "1" }).then(function (r) {
      if (r.ok) { takeLease(r.lease); note("You have control", "me"); } else note(r.message, "warn");
    });
  });

  setInterval(function () {
    if (!S.lease || S.rcBusy) return;
    var st = stickValues();
    var v = S.status && S.status.flight && S.status.flight.vehicle;
    S.rcBusy = true;
    control({
      action: "rc", lease: S.lease,
      f: st.f.toFixed(3), r: st.r.toFixed(3), u: st.u.toFixed(3), y: st.y.toFixed(3),
      sticks: S.sticksOn && v && v.connected ? "1" : "0"
    }).then(function (r) {
      S.rcBusy = false;
      if (!r.ok && r.message !== "No connection to the robot phone") dropLease("Control lost: " + r.message);
    });
  }, 100);

  // ------------------------------------------------------------------ hold-to-confirm buttons
  function holdable(btn, ms, done) {
    var t0 = 0, raf = 0, active = false;
    function set(p) { btn.style.setProperty("--p", p); }
    function step() {
      var p = Math.min(1, (performance.now() - t0) / ms);
      set(p);
      if (p >= 1) { active = false; set(0); done(); } else raf = requestAnimationFrame(step);
    }
    function start() {
      if (btn.disabled || active) return;
      active = true;
      t0 = performance.now();
      raf = requestAnimationFrame(step);
    }
    function cancel() {
      if (!active) return;
      active = false;
      cancelAnimationFrame(raf);
      set(0);
      $("actionTip").textContent = "Keep holding until the button fills.";
    }
    btn.addEventListener("pointerdown", function (e) { if (e.button === 0) { btn.setPointerCapture(e.pointerId); start(); } });
    btn.addEventListener("pointerup", cancel);
    btn.addEventListener("pointercancel", cancel);
    btn.addEventListener("lostpointercapture", cancel);
    btn.addEventListener("keydown", function (e) { if ((e.key === " " || e.key === "Enter") && !e.repeat) { e.preventDefault(); start(); } });
    btn.addEventListener("keyup", function (e) { if (e.key === " " || e.key === "Enter") cancel(); });
    btn.addEventListener("contextmenu", function (e) { e.preventDefault(); });
  }

  ["armBtn", "landBtn", "rtlBtn"].forEach(function (id) {
    holdable($(id), 800, function () { cmd($(id).dataset.cmd); });
  });
  holdable($("takeoffBtn"), 800, function () { cmd("TAKEOFF_" + $("takeoffAlt").value); });
  $("holdBtn").addEventListener("click", function () { cmd("HOLD"); });
  holdable($("estopBtn"), 600, function () { $("killDlg").showModal(); });
  $("killDlg").addEventListener("close", function () {
    if ($("killDlg").returnValue === "kill") cmd("KILL_CONFIRM");
  });
  $("modeSel").addEventListener("change", function () {
    var m = $("modeSel").value;
    cmd("MODE_" + m).then(function (r) {
      var v = S.status && S.status.flight && S.status.flight.vehicle;
      if (!r.ok && v) $("modeSel").value = v.mode;
      $("modeSel").blur();
    });
  });

  // ------------------------------------------------------------------ sticks: touch, keyboard, gamepad
  function setupPad(el, which) {
    var knob = el.querySelector(".knob");
    var id = null;
    function move(e) {
      var r = el.getBoundingClientRect();
      var rad = r.width / 2 * 0.82;
      var dx = (e.clientX - (r.left + r.width / 2)) / rad;
      var dy = (e.clientY - (r.top + r.height / 2)) / rad;
      var m = Math.hypot(dx, dy);
      if (m > 1) { dx /= m; dy /= m; }
      knob.style.setProperty("--kx", (dx * rad).toFixed(1) + "px");
      knob.style.setProperty("--ky", (dy * rad).toFixed(1) + "px");
      S.touch[which] = { x: dx, y: -dy };
    }
    el.addEventListener("pointerdown", function (e) {
      if (el.dataset.off === "1") return;
      id = e.pointerId;
      el.setPointerCapture(id);
      el.dataset.active = "1";
      move(e);
    });
    el.addEventListener("pointermove", function (e) { if (e.pointerId === id) move(e); });
    function end(e) {
      if (e.pointerId !== id) return;
      id = null;
      el.dataset.active = "0";
      knob.style.setProperty("--kx", "0px");
      knob.style.setProperty("--ky", "0px");
      S.touch[which] = null;
    }
    el.addEventListener("pointerup", end);
    el.addEventListener("pointercancel", end);
    el.addEventListener("lostpointercapture", end);
  }
  setupPad($("padL"), "L");
  setupPad($("padR"), "R");

  var KEYMAP = { w: ["f", 1], s: ["f", -1], a: ["r", -1], d: ["r", 1], q: ["y", -1], e: ["y", 1], r: ["u", 1], f: ["u", -1],
    arrowup: ["f", 1], arrowdown: ["f", -1], arrowleft: ["y", -1], arrowright: ["y", 1] };
  function typing(e) { var t = e.target; return t && (t.tagName === "INPUT" || t.tagName === "SELECT" || t.tagName === "TEXTAREA"); }
  document.addEventListener("keydown", function (e) {
    if (typing(e) || e.ctrlKey || e.metaKey || e.altKey) return;
    var k = e.key.toLowerCase();
    if (k === " " && document.activeElement === document.body) { S.keys = {}; e.preventDefault(); return; }
    if (KEYMAP[k] && S.lease && S.sticksOn) { S.keys[k] = true; e.preventDefault(); }
  });
  document.addEventListener("keyup", function (e) { delete S.keys[e.key.toLowerCase()]; });
  window.addEventListener("blur", function () { S.keys = {}; });

  function dead(v) { var d = 0.08; return Math.abs(v) < d ? 0 : (v - Math.sign(v) * d) / (1 - d); }
  function pollPad() {
    var pads = navigator.getGamepads ? navigator.getGamepads() : [];
    for (var i = 0; i < pads.length; i++) {
      var p = pads[i];
      if (p && p.connected && p.axes.length >= 4) {
        var a = { y: dead(p.axes[0]), u: -dead(p.axes[1]), r: dead(p.axes[2]), f: -dead(p.axes[3]) };
        S.pad = (a.y || a.u || a.r || a.f) ? a : null;
        return;
      }
    }
    S.pad = null;
  }

  function stickValues() {
    pollPad();
    var out = { f: 0, r: 0, u: 0, y: 0 };
    var kb = { f: 0, r: 0, u: 0, y: 0 };
    Object.keys(S.keys).forEach(function (k) { var m = KEYMAP[k]; if (m) kb[m[0]] += m[1]; });
    var src = S.pad || kb;
    out.f = src.f; out.r = src.r; out.u = src.u; out.y = src.y;
    if (S.touch.L) { out.y = dead(S.touch.L.x); out.u = dead(S.touch.L.y); }
    if (S.touch.R) { out.r = dead(S.touch.R.x); out.f = dead(S.touch.R.y); }
    ["f", "r", "u", "y"].forEach(function (k) { out[k] = Math.max(-1, Math.min(1, out[k])) * S.sens; });
    return out;
  }

  $("sticksToggle").addEventListener("change", function () {
    S.sticksOn = $("sticksToggle").checked;
    storeSet("localStorage", "sticks", S.sticksOn ? "1" : "0");
    if (S.status) render(S.status);
  });
  $("sens").value = String(Math.round(S.sens * 100));
  $("sensOut").textContent = Math.round(S.sens * 100) + "%";
  $("sens").addEventListener("input", function () {
    S.sens = Number($("sens").value) / 100;
    $("sensOut").textContent = $("sens").value + "%";
    storeSet("localStorage", "sens", $("sens").value);
  });

  // ------------------------------------------------------------------ camera controls
  $("lenses").addEventListener("click", function (e) {
    var b = e.target.closest("button");
    if (b && !b.disabled) cmd("SWITCH_CAM_" + b.dataset.index);
  });
  function zoomFromSlider() {
    var z = $("zoom");
    var min = Number(z.dataset.min), max = Number(z.dataset.max);
    return min * Math.pow(max / min, Number(z.value) / 1000);
  }
  $("zoom").addEventListener("input", function () { S.zoomDragging = true; $("zoomOut").textContent = zoomText(zoomFromSlider()); });
  $("zoom").addEventListener("change", function () {
    S.zoomDragging = false;
    cmd("SET_ZOOM_" + zoomFromSlider().toFixed(2), true);
  });
  $("detToggle").addEventListener("change", function () { cmd($("detToggle").checked ? "RESUME_DETECTION" : "PAUSE_DETECTION", true); });
  document.querySelectorAll(".seg button").forEach(function (b) {
    b.addEventListener("click", function () { cmd("SET_FPS_" + b.dataset.fps, true); });
  });

  var videoRetry = 0;
  function startVideo() {
    var img = $("video");
    if (!S.videoOn) { img.removeAttribute("src"); return; }
    img.src = withToken("stream.mjpg", { t: Date.now() });
  }
  $("video").addEventListener("load", function () { $("videoNote").dataset.err = "0"; });
  $("video").addEventListener("error", function () {
    if (!S.videoOn) return;
    var n = $("videoNote");
    n.dataset.err = "1";
    n.hidden = false;
    n.textContent = "No video right now (camera off, or too many viewers). Retrying.";
    clearTimeout(videoRetry);
    videoRetry = setTimeout(startVideo, 3000);
  });
  $("videoBtn").addEventListener("click", function () {
    S.videoOn = !S.videoOn;
    $("videoBtn").textContent = S.videoOn ? "Pause video" : "Show video";
    $("videoNote").dataset.err = "0";
    startVideo();
    if (S.status) render(S.status);
  });
  $("snapBtn").addEventListener("click", function () {
    var a = $("snapBtn");
    a.href = withToken("snapshot.jpg", { t: Date.now() });
    a.download = "robot-" + new Date().toISOString().replace(/[:T]/g, "-").slice(0, 19) + ".jpg";
  });

  // ------------------------------------------------------------------ settings, theme, layout
  $("settingsBtn").addEventListener("click", function () {
    var ctl = S.status && S.status.flight && S.status.flight.control;
    if (ctl) { $("fsAction").value = ctl.failsafe_action; $("fsSeconds").value = String(ctl.failsafe_seconds); }
    $("hudToggle").checked = S.hudOn;
    $("settingsDlg").showModal();
  });
  $("settingsDlg").addEventListener("close", function () {
    if ($("settingsDlg").returnValue !== "save") return;
    S.hudOn = $("hudToggle").checked;
    storeSet("localStorage", "hud", S.hudOn ? "1" : "0");
    var fl = S.status && S.status.flight;
    if (fl && fl.enabled) cmd("FAILSAFE_" + $("fsAction").value + "_" + $("fsSeconds").value);
  });

  function effectiveTheme() {
    var t = document.documentElement.dataset.theme;
    if (t) return t;
    return window.matchMedia && matchMedia("(prefers-color-scheme: dark)").matches ? "night" : "day";
  }
  function applyTheme(t) {
    if (t) document.documentElement.dataset.theme = t; else delete document.documentElement.dataset.theme;
    var eff = effectiveTheme();
    $("themeBtn").textContent = eff === "night" ? "Day" : "Night";
    $("themeBtn").setAttribute("aria-pressed", String(eff === "night"));
  }
  applyTheme(storeGet("localStorage", "theme", ""));
  $("themeBtn").addEventListener("click", function () {
    var next = effectiveTheme() === "night" ? "day" : "night";
    storeSet("localStorage", "theme", next);
    applyTheme(next);
  });
  $("moreBtn").addEventListener("click", function () {
    var on = document.body.classList.toggle("more");
    $("moreBtn").setAttribute("aria-expanded", String(on));
  });

  // ------------------------------------------------------------------ flight instruments over the video
  var hud = $("hud");
  var ctx = hud.getContext("2d");
  var lastHud = 0;
  var FONT = "'B612', system-ui, sans-serif";
  function videoRect(w, h) {
    var img = $("video");
    var iw = img.naturalWidth, ih = img.naturalHeight;
    if (!iw || !ih || !S.videoOn) return { x: 0, y: 0, w: w, h: h };
    var s = Math.min(w / iw, h / ih);
    return { x: (w - iw * s) / 2, y: (h - ih * s) / 2, w: iw * s, h: ih * s };
  }
  function line(x1, y1, x2, y2, color, width) {
    ctx.lineCap = "round";
    ctx.strokeStyle = "rgba(0,0,0,0.7)";
    ctx.lineWidth = width + 3;
    ctx.beginPath(); ctx.moveTo(x1, y1); ctx.lineTo(x2, y2); ctx.stroke();
    ctx.strokeStyle = color;
    ctx.lineWidth = width;
    ctx.beginPath(); ctx.moveTo(x1, y1); ctx.lineTo(x2, y2); ctx.stroke();
  }
  function plate(x, y, w, h) {
    var rr = Math.min(8, h / 3);
    ctx.fillStyle = "rgba(4, 9, 14, 0.5)";
    ctx.beginPath();
    ctx.moveTo(x + rr, y); ctx.arcTo(x + w, y, x + w, y + h, rr); ctx.arcTo(x + w, y + h, x, y + h, rr);
    ctx.arcTo(x, y + h, x, y, rr); ctx.arcTo(x, y, x + w, y, rr); ctx.closePath();
    ctx.fill();
  }
  /* A block of text lines on a dark plate. lines: [[text, size, color, bold]]; align left|right|center. */
  function cluster(lines, x, y, align) {
    var padX = 8, padY = 5, widths = [], h = 0;
    lines.forEach(function (l) {
      ctx.font = (l[3] === false ? "400 " : "700 ") + l[1] + "px " + FONT;
      widths.push(ctx.measureText(l[0]).width);
      h += l[1] * 1.18;
    });
    var w = Math.max.apply(null, widths) + 2 * padX;
    var left = align === "left" ? x : align === "right" ? x - w : x - w / 2;
    plate(left, y, w, h + 2 * padY);
    var yy = y + padY;
    lines.forEach(function (l, i) {
      ctx.font = (l[3] === false ? "400 " : "700 ") + l[1] + "px " + FONT;
      ctx.textBaseline = "top";
      ctx.textAlign = align;
      ctx.fillStyle = l[2] || "#ffffff";
      var tx = align === "left" ? left + padX : align === "right" ? left + w - padX : left + w / 2;
      ctx.fillText(l[0], tx, yy + l[1] * 0.06);
      yy += l[1] * 1.18;
    });
    return { x: left, y: y, w: w, h: h + 2 * padY };
  }
  function bearing(lat1, lon1, lat2, lon2) {
    var p1 = lat1 * Math.PI / 180, p2 = lat2 * Math.PI / 180, dl = (lon2 - lon1) * Math.PI / 180;
    var y = Math.sin(dl) * Math.cos(p2);
    var x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
    return (Math.atan2(y, x) * 180 / Math.PI + 360) % 360;
  }
  var CARD = ["N", "NE", "E", "SE", "S", "SW", "W", "NW"];
  var DIM = "#c8d3da";

  function drawHud(now) {
    requestAnimationFrame(drawHud);
    if (now - lastHud < 50) return;
    lastHud = now;
    var dpr = window.devicePixelRatio || 1;
    var cw = hud.clientWidth, ch = hud.clientHeight;
    if (hud.width !== Math.round(cw * dpr) || hud.height !== Math.round(ch * dpr)) {
      hud.width = Math.round(cw * dpr);
      hud.height = Math.round(ch * dpr);
    }
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, cw, ch);
    var fl = S.status && S.status.flight;
    var v = fl && fl.enabled ? fl.vehicle : null;
    if (!S.hudOn || !v || !v.connected) return;
    var r = videoRect(cw, ch);
    // keep clear of the top bar when it floats over the video (phones held sideways)
    var bar = document.querySelector(".bar");
    var inset = 0;
    if (getComputedStyle(bar).position === "fixed") {
      inset = bar.offsetHeight;
      var ban = $("banner");
      if (!ban.hidden) inset += ban.offsetHeight;
    }
    var top = Math.max(r.y, inset), bottom = r.y + r.h;
    var cx = r.x + r.w / 2, cy = r.y + r.h / 2;
    var big = Math.max(16, Math.min(30, r.h / 13));
    var small = Math.max(11, Math.round(big * 0.5));
    var pad = Math.max(8, r.w * 0.018);

    // artificial horizon: moves with roll and pitch; 10° marks above and below
    if (v.att && v.att.roll !== null && v.att.pitch !== null) {
      var ppd = r.h / 50;
      ctx.save();
      ctx.beginPath();
      ctx.rect(r.x, top, r.w, bottom - top);
      ctx.clip();
      ctx.translate(cx, cy);
      ctx.rotate(-v.att.roll * Math.PI / 180);
      ctx.translate(0, v.att.pitch * ppd);
      var span = r.w * 0.3, gap = r.w * 0.075;
      line(-span, 0, -gap, 0, "#ffffff", 2);
      line(gap, 0, span, 0, "#ffffff", 2);
      [-10, 10].forEach(function (deg) {
        var y = -deg * ppd, half = r.w * 0.05;
        line(-half, y, -half * 0.4, y, "rgba(255,255,255,0.75)", 1.5);
        line(half * 0.4, y, half, y, "rgba(255,255,255,0.75)", 1.5);
      });
      ctx.restore();
    }
    // aircraft reference, fixed in the centre (amber, as on a flight display)
    var a = r.w * 0.045;
    ctx.lineJoin = "round";
    line(cx - a * 1.7, cy, cx - a * 0.6, cy, "#ffb000", 3);
    line(cx - a * 0.6, cy, cx, cy + a * 0.42, "#ffb000", 3);
    line(cx, cy + a * 0.42, cx + a * 0.6, cy, "#ffb000", 3);
    line(cx + a * 0.6, cy, cx + a * 1.7, cy, "#ffb000", 3);

    // top row: mode + armed (left), heading (centre), battery (right)
    var modeLines = [[v.mode || "–", Math.round(big * 0.72), "#f4b3ea"]];
    if (v.armed) modeLines.push(["Armed", small, "#ff8a7d"]);
    cluster(modeLines, r.x + pad, top + pad, "left");
    if (v.heading >= 0) cluster([[v.heading + "°", Math.round(big * 0.78)], [CARD[Math.round(v.heading / 45) % 8], small, DIM, false]], cx, top + pad, "center");
    var b = v.battery;
    var batLines = [];
    if (b.pct >= 0) batLines.push([b.pct + "%", Math.round(big * 0.72), b.pct <= 20 ? "#ff8a7d" : b.pct <= 40 ? "#ffc56b" : "#ffffff"]);
    if (b.v !== null) batLines.push([b.v.toFixed(1) + " V", small, DIM, false]);
    if (batLines.length) cluster(batLines, r.x + r.w - pad, top + pad, "right");

    // speed (left) and altitude (right), centred on the horizon line
    var midY = cy - big * 1.15;
    cluster([["Speed", small, DIM, false], [fmt(v.ground_speed, 1), big], ["m/s", small, DIM, false]], r.x + pad, midY, "left");
    var climb = v.climb === null ? "m" : "m  " + (v.climb > 0.05 ? "▲" : v.climb < -0.05 ? "▼" : "") + Math.abs(v.climb).toFixed(1);
    cluster([["Altitude", small, DIM, false], [fmt(v.pos.alt, 1), big], [climb, small, DIM, false]], r.x + r.w - pad, midY, "right");

    // bottom centre: arrow pointing home, and the distance
    if (v.home && v.home.dist !== null && v.pos.lat !== null && v.heading >= 0) {
      var box = cluster([["      Home " + dist(v.home.dist), Math.round(big * 0.62)]], cx, bottom - pad - big * 1.15, "center");
      var rel = (bearing(v.pos.lat, v.pos.lon, v.home.lat, v.home.lon) - v.heading) * Math.PI / 180;
      var s = big * 0.4;
      ctx.save();
      ctx.translate(box.x + 8 + s, box.y + box.h / 2);
      ctx.rotate(rel);
      ctx.beginPath();
      ctx.moveTo(0, -s); ctx.lineTo(s * 0.72, s * 0.8); ctx.lineTo(0, s * 0.38); ctx.lineTo(-s * 0.72, s * 0.8); ctx.closePath();
      ctx.fillStyle = "#62d394";
      ctx.fill();
      ctx.restore();
    }
  }
  requestAnimationFrame(drawHud);

  // ------------------------------------------------------------------ start
  connectEvents();
  startVideo();
  fetch("health", { cache: "no-store" }).then(function (r) { return r.json(); }).then(function (h) {
    if (h.token_required && !S.token) askToken();
  }, function () { /* offline: the banner says so */ });
})();
