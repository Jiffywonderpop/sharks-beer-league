// Vercel serverless function — serves a live .ics feed for given teams.
// GET /api/ics?teams=Team+A,Team+B
//
// Fetches the current SIAHL schedule, filters to the requested teams,
// and returns a valid iCalendar file. Calendar apps subscribe to this URL
// and refresh it automatically (Google Calendar ~24h, Apple Calendar ~1h).

const { parse } = require('node-html-parser');

const SCHEDULE_URL =
  'https://stats.sharksice.timetoscore.com/display-schedule.php?stat_class=1&league=1';

const MONTHS = {
  Jan:1, Feb:2, Mar:3, Apr:4, May:5,  Jun:6,
  Jul:7, Aug:8, Sep:9, Oct:10, Nov:11, Dec:12,
};

const RINKS = {
  'san jose': 'Sharks Ice at San Jose, 1500 S 10th St, San Jose, CA 95112',
  'fremont':  'Solar4America Ice at Fremont, 44388 Old Warm Springs Blvd, Fremont, CA 94538',
  'oakland':  'Oakland Ice Center, 519 18th St, Oakland, CA 94612',
};

module.exports = async function handler(req, res) {
  res.setHeader('Access-Control-Allow-Origin', '*');
  if (req.method === 'OPTIONS') { res.status(200).end(); return; }

  // Parse ?teams= query param — comma-separated, case-insensitive
  const teams = (req.query.teams ?? '')
    .split(',')
    .map(t => t.trim().toLowerCase())
    .filter(Boolean);

  if (!teams.length) {
    res.status(400).json({ error: 'Specify teams: ?teams=Team+A,Team+B' });
    return;
  }

  // Fetch schedule
  let html;
  try {
    const r = await fetch(SCHEDULE_URL, {
      headers: { 'User-Agent': 'Mozilla/5.0 (compatible; SharksLeagueBot/1.0)' },
    });
    html = await r.text();
  } catch (err) {
    res.status(502).json({ error: 'Failed to fetch schedule', detail: err.message });
    return;
  }

  // Parse and filter
  const games   = parseGames(html);
  const myGames = games.filter(g =>
    teams.includes(g.awayTeam.toLowerCase()) ||
    teams.includes(g.homeTeam.toLowerCase())
  );

  // Return iCalendar
  res.setHeader('Content-Type', 'text/calendar; charset=utf-8');
  res.setHeader('Content-Disposition', 'inline; filename="sharks_schedule.ics"');
  // Cache for 1 hour; stale-while-revalidate lets calendar apps get a fast response
  // while a fresh fetch happens in the background
  res.setHeader('Cache-Control', 'public, max-age=3600, stale-while-revalidate=7200');
  res.status(200).send(buildICS(myGames));
};

// ── Parsing ───────────────────────────────────────────────────────────────────

function parseGames(html) {
  const root  = parse(html);
  const games = [];

  for (const row of root.querySelectorAll('table tr')) {
    const cells = row.querySelectorAll('td');
    if (cells.length < 11) continue;

    const division = cells[5].text.trim();
    if (!division.toLowerCase().includes('division')) continue;

    const gameId   = cells[0].text.trim();
    const date     = cells[1].text.trim();
    const time     = cells[2].text.trim();
    const rink     = cells[3].text.trim();
    const awayTeam = cells[6].text.trim();
    const homeTeam = cells[8].text.trim();

    if (!date || !awayTeam || !homeTeam) continue;

    const { ms, icsDate } = parseDateTime(date, time);
    games.push({ gameId, date, time, rink, division, awayTeam, homeTeam, startMs: ms, icsDate });
  }

  return games.sort((a, b) => a.startMs - b.startMs);
}

// "Wed Sep 3" + "9:15 PM" → { ms (epoch), icsDate (PT wall-clock for TZID) }
function parseDateTime(dateStr, timeStr) {
  const probe = new Date(`${dateStr}, 2000 ${timeStr}`);
  if (isNaN(probe)) return { ms: 0, icsDate: '' };

  const month = probe.getMonth(); // 0-based
  const year  = month >= 8 ? new Date().getFullYear() - 1 : new Date().getFullYear();
  const ms    = new Date(`${dateStr}, ${year} ${timeStr}`).getTime() || 0;

  const parts = dateStr.trim().split(/\s+/);
  const mo    = MONTHS[parts[1]];
  const day   = parseInt(parts[2]);
  const m     = timeStr.trim().match(/^(\d+):(\d+)\s*(AM|PM)$/i);
  if (!mo || !m) return { ms, icsDate: '' };

  let h = parseInt(m[1]);
  const min = parseInt(m[2]);
  if (m[3].toUpperCase() === 'PM' && h !== 12) h += 12;
  if (m[3].toUpperCase() === 'AM' && h === 12) h = 0;

  return { ms, icsDate: `${year}${pad(mo)}${pad(day)}T${pad(h)}${pad(min)}00` };
}

// ── ICS builder ───────────────────────────────────────────────────────────────

function buildICS(games) {
  const stamp = new Date().toISOString().replace(/[-:]/g, '').replace(/\.\d{3}/, '');

  const lines = [
    'BEGIN:VCALENDAR',
    'VERSION:2.0',
    'PRODID:-//Sharks Beer League//Hockey Schedule//EN',
    'CALSCALE:GREGORIAN',
    'METHOD:PUBLISH',
    'X-WR-CALNAME:Sharks Hockey Schedule',
    'X-WR-TIMEZONE:America/Los_Angeles',
    'REFRESH-INTERVAL;VALUE=DURATION:PT1H',
    'X-PUBLISHED-TTL:PT1H',
  ];

  for (const g of games) {
    if (!g.icsDate) continue;
    lines.push(
      'BEGIN:VEVENT',
      `UID:siahl-${g.gameId}@sharks-beer-league`,
      `DTSTAMP:${stamp}`,
      `DTSTART;TZID=America/Los_Angeles:${g.icsDate}`,
      `DTEND;TZID=America/Los_Angeles:${icsAddMinutes(g.icsDate, 90)}`,
      `SUMMARY:${g.awayTeam} @ ${g.homeTeam}`,
      `LOCATION:${formatRink(g.rink)}`,
      `DESCRIPTION:Division: ${g.division}\\nGame ID: ${g.gameId}\\nvia SIAHL Beer League`,
      'END:VEVENT',
    );
  }

  lines.push('END:VCALENDAR');
  return lines.join('\r\n') + '\r\n';
}

function icsAddMinutes(icsDate, mins) {
  const y  = +icsDate.slice(0, 4),  mo = +icsDate.slice(4, 6) - 1;
  const d  = +icsDate.slice(6, 8),  h  = +icsDate.slice(9, 11);
  const mn = +icsDate.slice(11, 13);
  const dt = new Date(y, mo, d, h, mn + mins);
  return `${dt.getFullYear()}${pad(dt.getMonth()+1)}${pad(dt.getDate())}T${pad(dt.getHours())}${pad(dt.getMinutes())}00`;
}

function formatRink(rink) {
  const r = rink.toLowerCase();
  for (const [key, addr] of Object.entries(RINKS)) {
    if (r.includes(key)) return `${rink} — ${addr}`;
  }
  return rink;
}

const pad = n => String(n).padStart(2, '0');
