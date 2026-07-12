export const SCHEDULE_URL =
  'https://stats.sharksice.timetoscore.com/display-schedule.php?stat_class=1&league=1';

export const MONTHS = {
  Jan: 1, Feb: 2, Mar: 3, Apr: 4, May: 5,  Jun: 6,
  Jul: 7, Aug: 8, Sep: 9, Oct: 10, Nov: 11, Dec: 12
};

export const CALENDAR_NAME       = 'SIAHL Beer League';
export const GAME_DURATION_MS    = 90 * 60 * 1000;
export const SOURCE_TAG          = 'siahl-beer-league';   // stored in extendedProperties
export const SYNC_ALARM_NAME     = 'siahl-sync';
export const SYNC_INTERVAL_MIN   = 360;                   // 6 hours

// Pre-configured webcal server URL baked in at package time.
// Teammates get this automatically without any setup.
// Set by package.sh — do not edit manually.
export const DEFAULT_SERVER_URL  = '';
