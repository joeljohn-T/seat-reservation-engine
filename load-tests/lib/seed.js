// Creates venues and events through the public API (POST /venues, POST /events).
//
// Every scenario calls these from setup(), so each run works on brand-new events and never
// depends on what an earlier run left behind. Layouts are a grid of rows R1..Rn with the
// same number of seats each; api.js#adjacentSeats relies on that naming.
import http from 'k6/http';
import { API } from './api.js';

// The server allows at most 200 rows per section and 500 seats per row, so big venues are
// split into sections of up to 200 rows.
const MAX_ROWS_PER_SECTION = 200;

function post(path, payload) {
  const res = http.post(`${API}${path}`, JSON.stringify(payload), {
    headers: { 'Content-Type': 'application/json' },
    tags: { name: `POST ${path}`, endpoint: 'seed' },
  });
  if (res.status !== 201) {
    throw new Error(`POST ${path} returned ${res.status}: ${res.body}`);
  }
  return res.json();
}

/** Creates a venue of `rows` x `seatsPerRow` seats. Returns { venueId, sections, layout }. */
export function createVenue(name, rows, seatsPerRow) {
  const sections = [];
  for (let start = 1; start <= rows; start += MAX_ROWS_PER_SECTION) {
    const sectionRows = [];
    for (let r = start; r < Math.min(start + MAX_ROWS_PER_SECTION, rows + 1); r++) {
      sectionRows.push({ label: `R${r}`, seats: seatsPerRow });
    }
    sections.push({ name: `S${sections.length + 1}`, rows: sectionRows });
  }
  const venue = post('/venues', { name, layout: { sections } });
  return { venueId: venue.id, sections: sections.map((s) => s.name), layout: { rows, seatsPerRow } };
}

/** Creates an ON_SALE event on a venue from createVenue, every seat priced at 50.00. */
export function createEvent(venue, name) {
  const sectionPrices = {};
  venue.sections.forEach((s) => {
    sectionPrices[s] = 5000;
  });
  const event = post('/events', {
    venueId: venue.venueId,
    name,
    startsAt: new Date(Date.now() + 30 * 24 * 3600 * 1000).toISOString(),
    sectionPrices,
  });
  return { eventId: event.id, seats: event.seats.total, layout: venue.layout };
}

/** A tag that keeps user ids unique across runs against the same database. */
export function runId() {
  return Date.now().toString(36);
}
