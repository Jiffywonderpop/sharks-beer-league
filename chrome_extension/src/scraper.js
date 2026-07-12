import { SCHEDULE_URL, MONTHS, GAME_DURATION_MS } from './constants.js';

// ── Public API ────────────────────────────────────────────────────────────────

export async function fetchAndParseGames() {
  const res  = await fetch(SCHEDULE_URL);
  const html = await res.text();
  return parseGames(html);
}

export function parseGames(html) {
  const parser = new DOMParser();
  const doc    = parser.parseFromString(html, 'text/html');
  const games  = [];

  for (const row of doc.querySelectorAll('table tr')) {
    const cells = row.querySelectorAll('td');
    if (cells.length < 11) continue;

    const division = cells[5].textContent.trim();
    if (!division.toLowerCase().includes('division')) continue;

    const gameId   = cells[0].textContent.trim();
    const date     = cells[1].textContent.trim();
    const time     = cells[2].textContent.trim();
    const rink     = cells[3].textContent.trim();
    const awayTeam = cells[6].textContent.trim();
    const homeTeam = cells[8].textContent.trim();

    if (!date || !awayTeam || !homeTeam) continue;

    const { ms, icsDate } = parseGameDateTime(date, time);
    games.push({ gameId, date, time, rink, division, awayTeam, homeTeam, startTimeMs: ms, icsDate });
  }

  return games.sort(
    (a, b) => a.startTimeMs - b.startTimeMs || a.division.localeCompare(b.division)
  );
}

export function extractDivisions(games) {
  const map = new Map();
  for (const game of games) {
    if (!map.has(game.division)) map.set(game.division, new Set());
    map.get(game.division).add(game.awayTeam);
    map.get(game.division).add(game.homeTeam);
  }
  return [...map.entries()]
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([name, teams]) => ({ name, teams: [...teams].sort() }));
}

export function filterGames(games, selectedTeams) {
  const set = selectedTeams instanceof Set ? selectedTeams : new Set(selectedTeams);
  return games.filter(g => set.has(g.awayTeam) || set.has(g.homeTeam));
}

// Fingerprint for a game — detects reschedules and rink changes
export function gameFingerprint(game) {
  return `${game.startTimeMs}|${game.rink}`;
}

export function buildICS(games) {
  const stamp = toUTCDatetime(Date.now());

  const lines = [
    'BEGIN:VCALENDAR',
    'VERSION:2.0',
    'PRODID:-//Sharks Beer League//Hockey Schedule//EN',
    'CALSCALE:GREGORIAN',
    'METHOD:PUBLISH',
    'X-WR-CALNAME:Sharks Hockey Schedule',
    'X-WR-TIMEZONE:America/Los_Angeles',
  ];

  for (const game of games) {
    if (!game.icsDate) continue;
    const dtEnd = icsDateAddMs(game.icsDate, GAME_DURATION_MS);
    lines.push(
      'BEGIN:VEVENT',
      `UID:siahl-game-${game.gameId}@sharks.beerleague`,
      `DTSTAMP:${stamp}`,
      `DTSTART;TZID=America/Los_Angeles:${game.icsDate}`,
      `DTEND;TZID=America/Los_Angeles:${dtEnd}`,
      `SUMMARY:${game.awayTeam} @ ${game.homeTeam}`,
      `LOCATION:${formatRinkLocation(game.rink)}`,
      `DESCRIPTION:Division: ${game.division}\\nGame ID: ${game.gameId}\\nvia SIAHL Beer League`,
      'END:VEVENT'
    );
  }

  lines.push('END:VCALENDAR');
  return lines.join('\r\n') + '\r\n';
}

export function formatRinkLocation(rink) {
  const r = rink.toLowerCase();
  if (r.includes('san jose'))
    return `${rink} — Sharks Ice at San Jose, 1500 S 10th St, San Jose, CA 95112`;
  if (r.includes('fremont'))
    return `${rink} — Solar4America Ice at Fremont, 44388 Old Warm Springs Blvd, Fremont, CA 94538`;
  if (r.includes('oakland'))
    return `${rink} — Oakland Ice Center, 519 18th St, Oakland, CA 94612`;
  return rink;
}

// ── Internal helpers ──────────────────────────────────────────────────────────

// Parse "Wed Sep 3" + "9:15 PM" → { ms (epoch), icsDate (PT wall-clock string) }
function parseGameDateTime(dateStr, timeStr) {
  // Probe with a dummy year to determine the month
  const probe = new Date(`${dateStr}, 2000 ${timeStr}`);
  if (isNaN(probe)) return { ms: 0, icsDate: '' };

  const month       = probe.getMonth(); // 0-based
  const currentYear = new Date().getFullYear();
  // SIAHL season Sep–Apr: Sep–Dec belong to the earlier calendar year
  const year = month >= 8 ? currentYear - 1 : currentYear;

  const ms      = new Date(`${dateStr}, ${year} ${timeStr}`).getTime() || 0;
  const icsDate = buildICSDatetime(dateStr, timeStr, year);
  return { ms, icsDate };
}

// Returns "YYYYMMDDTHHmmss" — Pacific wall-clock time for use with TZID=America/Los_Angeles
function buildICSDatetime(dateStr, timeStr, year) {
  const parts = dateStr.trim().split(/\s+/); // ["Wed","Sep","3"]
  if (parts.length < 3) return '';
  const month = MONTHS[parts[1]];
  const day   = parseInt(parts[2]);
  if (!month || isNaN(day)) return '';

  const m = timeStr.trim().match(/^(\d+):(\d+)\s*(AM|PM)$/i);
  if (!m) return '';
  let h  = parseInt(m[1]);
  const min = parseInt(m[2]);
  const ap  = m[3].toUpperCase();
  if (ap === 'PM' && h !== 12) h += 12;
  if (ap === 'AM' && h === 12) h = 0;

  return (
    `${year}` +
    `${String(month).padStart(2, '0')}` +
    `${String(day).padStart(2, '0')}` +
    `T${String(h).padStart(2, '0')}` +
    `${String(min).padStart(2, '0')}00`
  );
}

// Add milliseconds to an ICS datetime string ("YYYYMMDDTHHmmss")
function icsDateAddMs(icsDate, addMs) {
  if (!icsDate || icsDate.length < 15) return icsDate;
  const y  = parseInt(icsDate.slice(0, 4));
  const mo = parseInt(icsDate.slice(4, 6)) - 1;
  const d  = parseInt(icsDate.slice(6, 8));
  const h  = parseInt(icsDate.slice(9, 11));
  const mn = parseInt(icsDate.slice(11, 13));
  const dt = new Date(y, mo, d, h, mn, 0, addMs);
  return (
    `${dt.getFullYear()}` +
    `${String(dt.getMonth() + 1).padStart(2, '0')}` +
    `${String(dt.getDate()).padStart(2, '0')}` +
    `T${String(dt.getHours()).padStart(2, '0')}` +
    `${String(dt.getMinutes()).padStart(2, '0')}00`
  );
}

// Format epoch ms as UTC ICS timestamp ("YYYYMMDDTHHmmssZ")
function toUTCDatetime(ms) {
  return new Date(ms).toISOString().replace(/[-:]/g, '').replace(/\.\d{3}/, '');
}
