import { describe, expect, it } from "vitest";
import {
  formatApiDateTime,
  localInputToUtcApi,
  parseApiUtcDate,
  utcApiToLocalInput,
} from "./datetime";

describe("datetime helpers", () => {
  it("parses naive backend timestamps as UTC", () => {
    expect(parseApiUtcDate("2026-12-30T12:00:00").toISOString()).toBe(
      "2026-12-30T12:00:00.000Z",
    );
    expect(parseApiUtcDate("2026-12-30T12:00:00.123456").toISOString()).toBe(
      "2026-12-30T12:00:00.123Z",
    );
    expect(parseApiUtcDate("2026-12-30 12:00:00").toISOString()).toBe(
      "2026-12-30T12:00:00.000Z",
    );
  });

  it("preserves explicit timezone designators", () => {
    expect(parseApiUtcDate("2026-12-30T20:00:00+08:00").toISOString()).toBe(
      "2026-12-30T12:00:00.000Z",
    );
    expect(parseApiUtcDate("2026-12-30T12:00:00Z").toISOString()).toBe(
      "2026-12-30T12:00:00.000Z",
    );
  });

  it("round-trips UTC API timestamps through datetime-local input values", () => {
    const originalUtc = "2026-09-30T08:15:17.123456";
    const localInput = utcApiToLocalInput(originalUtc);
    expect(localInputToUtcApi(localInput, originalUtc)).toBe(originalUtc);
    expect(localInputToUtcApi(localInput)).toBe("2026-09-30T08:15:00");
    expect(localInputToUtcApi("", originalUtc)).toBeNull();
    expect(localInputToUtcApi(null)).toBeNull();
  });

  it("formats UTC API strings safely", () => {
    expect(formatApiDateTime(null)).toBe("");
    expect(formatApiDateTime("not-a-date")).toBe("not-a-date");
    const expected = new Intl.DateTimeFormat("zh-CN", {
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
    }).format(new Date("2026-12-30T12:00:00Z"));
    expect(formatApiDateTime("2026-12-30T12:00:00")).toBe(expected);
  });
});
