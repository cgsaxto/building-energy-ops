/** Pure helpers for the charts: runs to shade, ticks that fit, axis labels. Kept apart so they are unit-tested. */

/** Consecutive indices where the predicate holds, as [first, last] pairs. */
export function runs<T>(items: T[], holds: (item: T) => boolean): [number, number][] {
  const out: [number, number][] = [];
  let start = -1;
  items.forEach((item, i) => {
    if (holds(item)) {
      if (start < 0) start = i;
    } else if (start >= 0) {
      out.push([start, i - 1]);
      start = -1;
    }
  });
  if (start >= 0) out.push([start, items.length - 1]);
  return out;
}

/** Every k-th candidate so that labels of `labelWidth` pixels fit in `width`. */
export function thin(candidates: number[], width: number, labelWidth: number): number[] {
  const fit = Math.max(1, Math.floor(width / labelWidth));
  const step = Math.max(1, Math.ceil(candidates.length / fit));
  return candidates.filter((_, i) => i % step === 0);
}

/** Axis values in full under 10,000 and compact from there (one style per axis). */
export function axisFormat(max: number): (value: number) => string {
  if (max >= 10_000) {
    return (v) => (v === 0 ? "0" : `${Math.round(v / 1000)}K`);
  }
  const digits = max < 10 ? 1 : 0;
  const f = new Intl.NumberFormat("en-IE", { maximumFractionDigits: digits, minimumFractionDigits: 0 });
  return (v) => f.format(v);
}

/** A point drawn alone (no defined neighbour) gets a marker, since a one-point line segment draws nothing. */
export function isolated<T>(items: T[], defined: (item: T) => boolean): number[] {
  return items.flatMap((item, i) =>
    defined(item) && !(i > 0 && defined(items[i - 1])) && !(i < items.length - 1 && defined(items[i + 1])) ? [i] : [],
  );
}
