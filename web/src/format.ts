const kwh = new Intl.NumberFormat("en-IE", { maximumFractionDigits: 0 });
const eur = new Intl.NumberFormat("en-IE", { style: "currency", currency: "EUR", maximumFractionDigits: 0 });
const day = new Intl.DateTimeFormat("en-IE", { day: "numeric", month: "short", year: "numeric", timeZone: "UTC" });
const weekday = new Intl.DateTimeFormat("en-IE", { weekday: "short", day: "numeric", month: "short", timeZone: "UTC" });
const precise = new Intl.NumberFormat("en-IE", { minimumFractionDigits: 1, maximumFractionDigits: 1 });

export const formatKwh = (value: number) => `${kwh.format(value)} kWh`;
export const formatEur = (value: number) => eur.format(value);

/** Rounded for prose: "about 19,300 kWh". */
export const roughKwh = (value: number) => formatKwh(value >= 1000 ? Math.round(value / 100) * 100 : value);

export const formatDay = (iso: string) => day.format(new Date(`${iso}T00:00:00Z`));

/** "Sat 3 Oct": a local date (YYYY-MM-DD) with its weekday. */
export function formatWeekday(iso: string): string {
  const parts = Object.fromEntries(
    weekday.formatToParts(new Date(`${iso}T00:00:00Z`)).map((part) => [part.type, part.value]),
  );
  return `${parts.weekday} ${parts.day} ${parts.month}`;
}

/** Hours and small days keep a decimal: "2.4 kWh", "1,284 kWh". */
export const formatKwhPrecise = (value: number) =>
  `${Math.abs(value) < 100 ? precise.format(value) : kwh.format(value)} kWh`;

/** An hour of a local day: "14:00". */
export const formatHour = (hour: number) => `${String(hour).padStart(2, "0")}:00`;

const WORDS = ["No", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine", "Ten"];

/** "Two cases", "12 cases", for the start of a sentence. */
export function count(n: number, singular: string, plural = `${singular}s`): string {
  return `${n <= 10 ? WORDS[n] : n} ${n === 1 ? singular : plural}`;
}

/** Signed percentage of actual over expected: "+12 %", "−3 %". */
export function versus(actual: number, expected: number): string {
  const change = Math.round((actual / expected - 1) * 100);
  return `${change > 0 ? "+" : change < 0 ? "−" : "±"}${Math.abs(change)} %`;
}
