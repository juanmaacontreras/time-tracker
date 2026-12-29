// Tres dispositivos que arrancan, pausan y paran el mismo cronómetro con avisos que no
// llegan, subidas que fallan y relojes corridos hasta 2 s. Al final, cuando todos hablaron
// con el servidor: el mismo estado en los tres, una sesión por arranque y nada ya parado
// corriendo. Corre contra el código REAL de web/index.html; la app usa las mismas reglas
// (RunMerge.kt, probado con los casos "cronómetro:" de tests/fixtures/shared.json).
// Uso: node tests/devices.test.js [semilla] [partidas]
"use strict";
const fs = require("fs");
const path = require("path");

const html = fs.readFileSync(path.join(__dirname, "../web/index.html"), "utf8");
const core = html.slice(html.indexOf("/* ====================== CONFIG"), html.indexOf("/* ====================== HELPERS DE FECHA"));
const GAMES = +process.argv[3] || 300;
let seed = +process.argv[2] || 1;
const rnd = () => (seed = (seed * 1103515245 + 12345) & 0x7fffffff) / 0x7fffffff;
const pick = a => a[Math.floor(rnd() * a.length)];
const clone = o => JSON.parse(JSON.stringify(o));

let time = 0, skew = 0;
Date.now = () => time + skew;

function device() {
  const mem = {}, out = {};
  const storage = {
    getItem: k => (k in mem ? mem[k] : null),
    setItem: (k, v) => { mem[k] = String(v); },
    removeItem: k => { delete mem[k]; }
  };
  new Function("module", "localStorage", "WebSocket", "document", core + "\nmodule.Store = Store;")(
    out, storage, undefined, { getElementById: () => ({}) });
  return out.Store;
}

function play() {
  time = 1.8e12;
  const devices = [device(), device(), device()];
  const clocks = devices.map(() => Math.floor(rnd() * 4000 - 2000));
  let row = null;
  const log = [];
  const sync = i => {
    skew = clocks[i];
    const r = devices[i].merge("default", row && clone(row));
    if (r.upload) row = clone(r.upload);
    return r.changed || !!r.upload;
  };
  devices[0].addActivity("A", "", "#000");
  devices[0].addActivity("B", "", "#000");
  const ids = devices[0].root().activities.map(a => a.id);
  devices.forEach((_, i) => sync(i));

  for (let k = 0; k < 14; k++) {
    time += Math.floor(rnd() * 480000) + 3000;
    const i = Math.floor(rnd() * 3), S = devices[i];
    skew = clocks[i];
    const what = S.runningActId() ? pick(["stop", "pause", "toggle", "resume"]) : "toggle";
    if (what === "toggle") S.toggle(pick(ids)); else S[what]();
    log.push(`${Math.round((time - 1.8e12) / 1000)}s ${i} ${what}`);
    if (rnd() < 0.8) sync(i);
    devices.forEach((_, j) => { if (rnd() < 0.5) sync(j); });
  }
  let rounds = 0;
  while (rounds < 8 && devices.map((_, i) => sync(i)).some(Boolean)) rounds++;

  const states = devices.map(S => {
    const o = S.root();
    return JSON.stringify([o.sessions.slice().sort((a, b) => (a.id < b.id ? -1 : 1)),
      o.runActId, o.runStart, o.runPaused, o.runPausedAt, o.runPausedAccum, o.runChangedAt]);
  });
  const o = devices[0].root();
  const live = o.sessions.filter(s => !s.deleted);
  const wrong =
    rounds >= 8 ? "no se ponen de acuerdo" :
    new Set(states).size > 1 ? "quedaron distintos" :
    new Set(live.map(s => s.actId + s.start)).size !== live.length ? "dos sesiones del mismo arranque" :
    live.some(s => s.end <= s.start) ? "una sesión negativa" :
    o.sessions.some(s => s.actId === o.runActId && s.start === o.runStart) ? "corre algo que ya se paró" : "";
  return wrong && wrong + ": " + log.join(", ");
}

const bad = [];
for (let g = 0; g < GAMES; g++) { const w = play(); if (w) bad.push(w); }
bad.slice(0, 3).forEach(w => console.log("FAIL " + w));
console.log(`${GAMES} partidas con tres dispositivos, ${bad.length} mal.`);
process.exit(bad.length ? 1 : 0);
