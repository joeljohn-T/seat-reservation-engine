// Live demo page. Plain JavaScript, no framework and no build step.
//
// What it does:
//  1. Asks /api/v1/demo which event to show, loads its seat map, and opens a Server-Sent Events
//     stream (/api/v1/events/{id}/stream) that pushes every seat change.
//  2. Lets this tab's user select seats, hold them, confirm (mock payment) and release them,
//     using the same REST API as any other client.
//  3. Runs the race demo: many users go for one seat at once, and exactly one wins.
//
// The server is the source of truth. Live updates are applied as they arrive, and the seat map
// is also reloaded after (re)connecting, after a reset, and every 30 seconds.
"use strict";

const api = "/api/v1";
const state = {
  userId: userIdForThisTab(),
  demo: null,              // {eventId, eventName, strategy, holdTtlSeconds, maxSeatsPerHold, raceSize}
  seats: new Map(),        // seatId -> {seatId, rowLabel, seatNumber, section, priceCents, status}
  selected: new Set(),     // seat ids this user clicked on
  hold: null,              // this user's active hold: {id, seatIds, expiresAt (ms)}; see setHold
};
const $ = (id) => document.getElementById(id);

// Each tab is its own user: sessionStorage is per tab (localStorage would be shared).
function userIdForThisTab() {
  let id = sessionStorage.getItem("userId");
  if (!id) {
    id = "user-" + Math.random().toString(36).slice(2, 8);
    sessionStorage.setItem("userId", id);
  }
  return id;
}

// The active hold is also kept in sessionStorage, so reloading the page doesn't lose it.
function setHold(hold) {
  state.hold = hold;
  if (hold) sessionStorage.setItem("holdId", hold.id);
  else sessionStorage.removeItem("holdId");
}

async function restoreHold() {
  const id = sessionStorage.getItem("holdId");
  if (!id) return;
  try {
    const hold = await call("GET", "/holds/" + id);
    setHold(hold.status === "ACTIVE"
      ? { id: hold.id, seatIds: hold.seatIds, expiresAt: Date.now() + hold.secondsRemaining * 1000 }
      : null);
  } catch (error) {
    setHold(null);
  }
}

// ---- Talking to the API ---------------------------------------------------------------------

// fetch() wrapper: sends the user id, and turns a Problem Details error into an Error whose
// message is "CODE: detail".
async function call(method, path, { body, idempotent } = {}) {
  const headers = { "X-User-Id": state.userId };
  if (body !== undefined) headers["Content-Type"] = "application/json";
  if (idempotent) headers["Idempotency-Key"] = crypto.randomUUID(); // a new attempt, not a retry
  const response = await fetch(api + path, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (response.status === 204) return null;
  const data = await response.json().catch(() => ({}));
  if (!response.ok) {
    let text = (data.code || "HTTP_" + response.status) + ": " + (data.detail || response.statusText);
    const retryAfter = response.headers.get("Retry-After");
    if (retryAfter) text += " (retry in " + retryAfter + " s)";
    const error = new Error(text);
    error.code = data.code;
    throw error;
  }
  return data;
}

function showMessage(text, kind) {
  const el = $("message");
  el.textContent = text;
  el.className = "message " + (kind || "");
}

// ---- Seat map -------------------------------------------------------------------------------

async function loadSeatMap() {
  const map = await call("GET", "/events/" + state.demo.eventId + "/seats");
  state.seats.clear();
  for (const seat of map.seats) state.seats.set(seat.seatId, seat);
  // Drop selections that are no longer free.
  for (const id of [...state.selected]) {
    if (state.seats.get(id)?.status !== "AVAILABLE") state.selected.delete(id);
  }
  drawSeatMap();
}

function drawSeatMap() {
  const container = $("seat-map");
  container.replaceChildren();
  const rows = new Map(); // rowLabel -> seats, in seat order
  for (const seat of state.seats.values()) {
    if (!rows.has(seat.rowLabel)) rows.set(seat.rowLabel, []);
    rows.get(seat.rowLabel).push(seat);
  }
  const labels = [...rows.keys()].sort();
  for (const label of labels) {
    const seats = rows.get(label).sort((a, b) => a.seatNumber - b.seatNumber);
    const row = document.createElement("div");
    row.className = "row";
    row.append(rowLabel(label));
    seats.forEach((seat, i) => {
      if (i === Math.floor(seats.length / 2)) row.append(aisle());
      row.append(seatButton(seat));
    });
    row.append(rowLabel(label));
    container.append(row);
  }
  drawStats();
  drawControls();
}

function rowLabel(text) {
  const el = document.createElement("span");
  el.className = "row-label";
  el.textContent = text;
  return el;
}

function aisle() {
  const el = document.createElement("span");
  el.className = "aisle";
  return el;
}

function seatClass(seat) {
  if (seat.status === "AVAILABLE") return "available";
  if (seat.status === "BOOKED") return "booked";
  return state.hold && state.hold.seatIds.includes(seat.seatId) ? "mine" : "held";
}

function seatButton(seat) {
  const button = document.createElement("button");
  const kind = seatClass(seat);
  button.className = "seat " + kind + (state.selected.has(seat.seatId) ? " selected" : "");
  button.textContent = seat.seatNumber;
  button.title = seat.seatId + " · " + seat.section + " · " + formatPrice(seat.priceCents) + " · " + kind;
  button.disabled = kind !== "available";
  button.addEventListener("click", () => toggleSeat(seat.seatId));
  return button;
}

function toggleSeat(seatId) {
  if (state.selected.has(seatId)) {
    state.selected.delete(seatId);
  } else if (state.selected.size >= state.demo.maxSeatsPerHold) {
    showMessage("You can hold up to " + state.demo.maxSeatsPerHold + " seats at once.", "error");
    return;
  } else {
    state.selected.add(seatId);
  }
  drawSeatMap();
}

function drawStats() {
  const counts = { AVAILABLE: 0, HELD: 0, BOOKED: 0 };
  for (const seat of state.seats.values()) counts[seat.status]++;
  $("count-available").textContent = counts.AVAILABLE;
  $("count-held").textContent = counts.HELD;
  $("count-booked").textContent = counts.BOOKED;
}

// Applies one live update: [{seatId, status}, ...].
function applySeatChanges(changes) {
  for (const change of changes) {
    const seat = state.seats.get(change.seatId);
    if (!seat) continue;
    seat.status = change.status;
    if (change.status !== "AVAILABLE") state.selected.delete(change.seatId);
  }
  // My hold ended elsewhere (expired, or released in another way): forget it.
  if (state.hold && state.hold.seatIds.some((id) => state.seats.get(id)?.status === "AVAILABLE")) {
    setHold(null);
  }
  drawSeatMap();
}

// ---- Hold, confirm, release -----------------------------------------------------------------

async function holdSelected() {
  const seatIds = [...state.selected].sort();
  try {
    const hold = await call("POST", "/events/" + state.demo.eventId + "/holds", { body: { seatIds }, idempotent: true });
    setHold({ id: hold.id, seatIds: hold.seatIds, expiresAt: Date.now() + hold.secondsRemaining * 1000 });
    state.selected.clear();
    for (const id of hold.seatIds) state.seats.get(id).status = "HELD";
    showMessage("Held " + hold.seatIds.join(", ") + ". Confirm before the timer runs out.", "ok");
  } catch (error) {
    showMessage(error.message, "error");
    if (error.code === "SEAT_UNAVAILABLE") await loadSeatMap();
  }
  drawSeatMap();
}

async function confirmHold() {
  try {
    const booking = await call("POST", "/holds/" + state.hold.id + "/confirm", { idempotent: true });
    setHold(null);
    for (const id of booking.seatIds) state.seats.get(id).status = "BOOKED";
    showMessage("Booked " + booking.seatIds.join(", ") + " for " + formatPrice(booking.totalCents) + " (mock payment).", "ok");
  } catch (error) {
    showMessage(error.message, "error");
    if (["HOLD_EXPIRED", "HOLD_RELEASED", "HOLD_ALREADY_CONFIRMED"].includes(error.code)) {
      setHold(null);
      await loadSeatMap();
    }
  }
  drawSeatMap();
}

async function releaseHold() {
  try {
    await call("DELETE", "/holds/" + state.hold.id);
    for (const id of state.hold.seatIds) state.seats.get(id).status = "AVAILABLE";
    setHold(null);
    showMessage("Released.", "ok");
  } catch (error) {
    showMessage(error.message, "error");
  }
  drawSeatMap();
}

function drawControls() {
  $("hold-button").disabled = state.selected.size === 0 || state.hold !== null;
  $("confirm-button").disabled = state.hold === null;
  $("release-button").disabled = state.hold === null;
  const info = $("hold-info");
  if (state.hold) {
    const seconds = Math.max(0, Math.ceil((state.hold.expiresAt - Date.now()) / 1000));
    info.textContent = "Your hold: " + state.hold.seatIds.join(", ") + " · expires in " + seconds + " s";
  } else if (state.selected.size > 0) {
    info.textContent = "Selected: " + [...state.selected].sort().join(", ");
  } else {
    info.textContent = "Pick seats on the map, then hold them.";
  }
}

// Countdown: once a second. When it reaches zero the server expires the hold; the live update
// (or the next reload) then shows the seats as free again.
function tick() {
  if (state.hold && Date.now() >= state.hold.expiresAt) {
    setHold(null);
    showMessage("Your hold expired, so the seats were released.", "error");
    drawSeatMap();
  } else {
    drawControls();
  }
}

// ---- Race demo ------------------------------------------------------------------------------

async function race() {
  const button = $("race-button");
  button.disabled = true;
  button.textContent = "Racing…";
  try {
    const result = await call("POST", "/demo/race");
    const others = Object.entries(result.otherErrors).map(([code, n]) => n + " got " + code);
    $("race-headline").textContent = "Seat " + result.seatId + ": " + result.succeeded + " succeeded, "
      + result.conflicts + " got SEAT_UNAVAILABLE" + (others.length ? ", " + others.join(", ") : "");
    const l = result.latencyMs;
    $("race-details").textContent = result.requests + " simultaneous requests · strategy " + result.strategy
      + " · latency min " + l.min + " ms, p50 " + l.p50 + " ms, p95 " + l.p95 + " ms, max " + l.max + " ms"
      + (result.winner ? " · winner: " + result.winner : "");
    $("race-result").hidden = false;
  } catch (error) {
    showMessage(error.message, "error");
  } finally {
    button.disabled = false;
    button.textContent = "Start the race";
  }
}

// ---- Live updates ---------------------------------------------------------------------------

function openStream() {
  const stream = new EventSource(api + "/events/" + state.demo.eventId + "/stream");
  // Sent first on every (re)connection: reload, because updates missed while disconnected aren't replayed.
  stream.addEventListener("ready", () => {
    $("live-status").textContent = "connected";
    loadSeatMap().catch((error) => showMessage(error.message, "error"));
  });
  stream.addEventListener("seats", (event) => applySeatChanges(JSON.parse(event.data)));
  stream.addEventListener("reset", () => {
    setHold(null);
    state.selected.clear();
    showMessage("The demo was reset: every seat is free again.", "ok");
    loadSeatMap().catch((error) => showMessage(error.message, "error"));
  });
  // EventSource reconnects by itself after an error.
  stream.onerror = () => { $("live-status").textContent = "reconnecting…"; };
}

// ---- Start ----------------------------------------------------------------------------------

function formatPrice(cents) {
  return "$" + (cents / 100).toFixed(2);
}

async function start() {
  $("user-id").textContent = state.userId;
  try {
    state.demo = await call("GET", "/demo");
  } catch (error) {
    showMessage(error.message, "error");
    return;
  }
  $("strategy").textContent = state.demo.strategy;
  $("hold-ttl").textContent = state.demo.holdTtlSeconds + " s";
  $("max-seats").textContent = state.demo.maxSeatsPerHold;
  $("race-size").textContent = state.demo.raceSize;
  $("hold-button").addEventListener("click", holdSelected);
  $("confirm-button").addEventListener("click", confirmHold);
  $("release-button").addEventListener("click", releaseHold);
  $("race-button").addEventListener("click", race);
  await restoreHold();
  await loadSeatMap().catch((error) => showMessage(error.message, "error"));
  openStream();
  setInterval(tick, 1000);
  setInterval(() => loadSeatMap().catch(() => {}), 30000);
}

start();
