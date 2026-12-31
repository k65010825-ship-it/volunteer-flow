const HAS_TIMEZONE = /(?:Z|[+-]\d{2}:\d{2})$/i;

/**
 * Parses backend timestamp strings as UTC. Naive ISO LocalDateTime strings emitted by Spring Boot
 * (`2026-12-30T12:00:00` or `2026-12-30T12:00:00.123456`) represent UTC in VolunteerFlow.
 */
export function parseApiUtcDate(value: string): Date {
  const normalized = value.trim().replace(" ", "T");
  const withZone = HAS_TIMEZONE.test(normalized) ? normalized : `${normalized}Z`;
  return new Date(withZone);
}

/**
 * Formats an API UTC timestamp string in the user's browser local timezone.
 */
export function formatApiDateTime(
  value?: string | null,
  options: Intl.DateTimeFormatOptions = {
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
  },
): string {
  if (!value) return "";
  const date = parseApiUtcDate(value);
  if (Number.isNaN(date.getTime())) return value;
  return new Intl.DateTimeFormat("zh-CN", options).format(date);
}

/**
 * Converts a UTC API timestamp string into a local `YYYY-MM-DDTHH:mm` value suitable for
 * `<input type="datetime-local">`.
 */
export function utcApiToLocalInput(value?: string | null): string {
  if (!value) return "";
  const date = parseApiUtcDate(value);
  if (Number.isNaN(date.getTime())) return value.slice(0, 16);
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

/**
 * Converts a `<input type="datetime-local">` local value back into a naive UTC ISO string
 * (`YYYY-MM-DDTHH:mm:ss`) matching the backend's UTC `LocalDateTime` contract. Preserves
 * `originalUtc` (including seconds/microseconds) when the minute-resolution editor is unchanged.
 */
export function localInputToUtcApi(
  value?: string | null,
  originalUtc?: string | null,
): string | null {
  if (originalUtc && value === utcApiToLocalInput(originalUtc)) {
    return originalUtc;
  }
  if (!value) return null;
  const parsed = new Date(value);
  if (Number.isNaN(parsed.getTime())) return value;
  return parsed.toISOString().slice(0, 19);
}
