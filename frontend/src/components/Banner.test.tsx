import { cleanup, render, screen } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import Banner, { isWinterHoliday } from "./Banner";
import { Provider } from "./ui/provider";

afterEach(() => {
  cleanup();
  vi.useRealTimers();
});

it.each([
  [new Date(2026, 11, 16), true],
  [new Date(2026, 11, 15), false],
  [new Date(2027, 0, 6), true],
  [new Date(2027, 0, 7), false],
  [new Date(2026, 6, 1), false],
])("isWinterHoliday(%s) is %s", (date, expected) => {
  expect(isWinterHoliday(date)).toBe(expected);
});

it("shows the winter banner during the holiday season", () => {
  vi.useFakeTimers();
  vi.setSystemTime(new Date(2026, 11, 18));
  render(<Provider><Banner /></Provider>);

  expect(screen.getByAltText("Winter holidays").getAttribute("src")).toBe("/images/background/new-year.webp");
});

it("hides the winter banner outside the holiday season", () => {
  vi.useFakeTimers();
  vi.setSystemTime(new Date(2026, 6, 1));
  render(<Provider><Banner /></Provider>);

  expect(screen.queryByAltText("Winter holidays")).toBeNull();
});
