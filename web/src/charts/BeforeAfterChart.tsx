import { scaleLinear } from "d3-scale";
import { useRef, useState, type KeyboardEvent, type PointerEvent } from "react";

import type { VerificationDay } from "../api";
import { formatDay, formatKwhPrecise, formatWeekday } from "../format";
import { axisFormat, thin } from "./geometry";
import { useWidth } from "./useWidth";

const HEIGHT = 300;
const M = { top: 56, right: 16, bottom: 30, left: 52 };
const BAR_MAX = 24;
const TIP_WIDTH = 240;

/**
 * Before and after the fix (UI-03): each day the verification judged, the fault days and then the reporting
 * period, as a column of actual consumption with a tick at the normal baseline the verification used. The gap
 * between the two is the day's excess. One empty slot separates the periods, each headed by its name.
 */
export function BeforeAfterChart({ days }: { days: VerificationDay[] }) {
  const wrap = useRef<HTMLDivElement>(null);
  const width = useWidth(wrap);
  const [active, setActive] = useState<number | null>(null);

  const fault = days.filter((d) => d.period === "FAULT");
  const reporting = days.filter((d) => d.period === "REPORTING");
  const gap = fault.length && reporting.length ? 1 : 0;
  const slots = fault.length + gap + reporting.length;
  const slotOf = (i: number) => (i < fault.length ? i : i + gap);
  const ordered = [...fault, ...reporting];

  const x = scaleLinear()
    .domain([0, Math.max(slots, 1)])
    .range([M.left, width - M.right]);
  const step = x(1) - x(0);
  const bar = Math.min(BAR_MAX, step * 0.6);
  const max = Math.max(1, ...ordered.flatMap((d) => [d.actualKwh ?? 0, d.expectedKwh ?? 0]));
  const y = scaleLinear()
    .domain([0, max])
    .nice(5)
    .range([HEIGHT - M.bottom, M.top]);
  const yTicks = y.ticks(5);
  const yLabel = axisFormat(y.domain()[1]);
  const centre = (i: number) => x(slotOf(i) + 0.5);
  const labelled = new Set(thin(ordered.map((_, i) => i), width - M.left - M.right, 76));

  function moveTo(clientX: number) {
    const box = wrap.current?.getBoundingClientRect();
    if (!box || ordered.length === 0) return;
    const slot = Math.floor(x.invert(clientX - box.left));
    // Slots before the gap are fault days; the gap itself reads as the first reporting day.
    const i = slot < fault.length ? slot : Math.max(fault.length, slot - gap);
    setActive(Math.min(ordered.length - 1, Math.max(0, i)));
  }
  function onKey(e: KeyboardEvent) {
    const n = ordered.length;
    const move = { ArrowLeft: -1, ArrowRight: 1, Home: -n, End: n }[e.key];
    if (move === undefined) return;
    e.preventDefault();
    setActive((i) => Math.min(n - 1, Math.max(0, (i ?? n - 1) + move)));
  }

  /** A column with a 4px rounded top, square at the baseline. */
  function column(cx: number, value: number): string {
    const top = y(value);
    const base = y(0);
    const r = Math.min(4, (base - top) / 2, bar / 2);
    const l = cx - bar / 2;
    return `M${l},${base}V${top + r}Q${l},${top} ${l + r},${top}H${l + bar - r}Q${l + bar},${top} ${l + bar},${top + r}V${base}Z`;
  }

  const d = active == null ? null : ordered[active];
  const groups = [
    { name: "Before the fix", sub: "fault days", from: 0, to: fault.length - 1 },
    { name: "After the fix", sub: "reporting period", from: fault.length, to: ordered.length - 1 },
  ].filter((g) => g.to >= g.from);
  return (
    <div className="chart" ref={wrap}>
      <ul className="legend" aria-label="Legend">
        <li>
          <span className="key swatch actual" aria-hidden="true" /> Actual
        </li>
        <li>
          <span className="key line expected" aria-hidden="true" /> Normal baseline (what the building uses without the fault)
        </li>
      </ul>
      <svg
        width={width}
        height={HEIGHT}
        role="img"
        aria-label={`Daily consumption before and after the fix: ${fault.length} fault days and ${reporting.length} reporting days against the normal baseline`}
      >
        <g className="grid">
          {yTicks.map((t) => (
            <line key={t} x1={M.left} x2={width - M.right} y1={y(t)} y2={y(t)} />
          ))}
        </g>
        <g className="axis y">
          {yTicks.map((t) => (
            <text key={t} x={M.left - 8} y={y(t)} dy="0.32em" textAnchor="end">
              {yLabel(t)}
            </text>
          ))}
          <text x={M.left - 8} y={M.top - 14} textAnchor="end">
            kWh
          </text>
        </g>
        <g className="periods">
          {groups.map((g) => (
            <g key={g.name}>
              <text x={x(slotOf(g.from))} y={M.top - 38}>
                <tspan className="period-name">{g.name}</tspan>
                <tspan className="period-sub"> · {g.sub}</tspan>
              </text>
              <line x1={x(slotOf(g.from)) + 2} x2={x(slotOf(g.to) + 1) - 2} y1={M.top - 30} y2={M.top - 30} />
            </g>
          ))}
        </g>
        <g className="axis x">
          {ordered.map((day, i) =>
            labelled.has(i) ? (
              <text key={day.date} x={centre(i)} y={HEIGHT - M.bottom + 18} textAnchor="middle">
                {formatWeekday(day.date)}
              </text>
            ) : null,
          )}
        </g>
        <g className="columns">
          {ordered.map((day, i) =>
            day.actualKwh != null ? (
              <path
                key={day.date}
                className={`column${day.complete ? "" : " incomplete"}${active === i ? " on" : ""}`}
                d={column(centre(i), day.actualKwh)}
              />
            ) : null,
          )}
        </g>
        <g className="baseline">
          {ordered.map((day, i) =>
            day.expectedKwh != null ? (
              <g key={day.date}>
                <line className="ring" x1={centre(i) - bar / 2 - 4} x2={centre(i) + bar / 2 + 4} y1={y(day.expectedKwh)} y2={y(day.expectedKwh)} />
                <line x1={centre(i) - bar / 2 - 4} x2={centre(i) + bar / 2 + 4} y1={y(day.expectedKwh)} y2={y(day.expectedKwh)} />
              </g>
            ) : null,
          )}
        </g>
        <rect
          className="hit"
          x={M.left}
          y={0}
          width={Math.max(0, width - M.left - M.right)}
          height={HEIGHT}
          tabIndex={0}
          aria-label="Chart readout: use the left and right arrow keys to move between days"
          onPointerMove={(e: PointerEvent) => moveTo(e.clientX)}
          onPointerLeave={() => setActive(null)}
          onFocus={() => setActive((i) => i ?? ordered.length - 1)}
          onBlur={() => setActive(null)}
          onKeyDown={onKey}
        />
      </svg>
      {d && active != null && (
        <div
          className="tooltip"
          role="status"
          style={{ left: centre(active) + TIP_WIDTH + 24 > width ? centre(active) - TIP_WIDTH - 12 : centre(active) + 12, top: M.top }}
        >
          <p className="when">
            {formatDay(d.date)} · {d.period === "FAULT" ? "before the fix" : "after the fix"}
          </p>
          <dl>
            <div>
              <dt>
                <span className="key swatch actual" aria-hidden="true" /> Actual
              </dt>
              <dd>{d.actualKwh != null ? formatKwhPrecise(d.actualKwh) : "No readings"}</dd>
            </div>
            <div>
              <dt>
                <span className="key line expected" aria-hidden="true" /> Normal baseline
              </dt>
              <dd>{d.expectedKwh != null ? formatKwhPrecise(d.expectedKwh) : "—"}</dd>
            </div>
            {d.excessKwh != null && (
              <div>
                <dt>Excess</dt>
                <dd>{formatKwhPrecise(d.excessKwh)}</dd>
              </div>
            )}
            {d.avoidedKwh != null && (
              <div>
                <dt>Avoided</dt>
                <dd>{formatKwhPrecise(d.avoidedKwh)}</dd>
              </div>
            )}
          </dl>
          {!d.complete && <p className="tags">Incomplete data</p>}
        </div>
      )}
      <details className="table-view">
        <summary>Show the data as a table</summary>
        <div className="table-scroll">
          <table className="data">
            <thead>
              <tr>
                <th scope="col">Day</th>
                <th scope="col">Period</th>
                <th scope="col" className="num">Actual</th>
                <th scope="col" className="num">Normal baseline</th>
                <th scope="col" className="num">Excess</th>
                <th scope="col" className="num">Avoided</th>
              </tr>
            </thead>
            <tbody>
              {ordered.map((day) => (
                <tr key={day.date}>
                  <th scope="row">{formatWeekday(day.date)}</th>
                  <td>{day.period === "FAULT" ? "Before the fix" : "After the fix"}{day.complete ? "" : " (incomplete)"}</td>
                  <td className="num">{day.actualKwh != null ? formatKwhPrecise(day.actualKwh) : "—"}</td>
                  <td className="num">{day.expectedKwh != null ? formatKwhPrecise(day.expectedKwh) : "—"}</td>
                  <td className="num">{day.excessKwh != null ? formatKwhPrecise(day.excessKwh) : "—"}</td>
                  <td className="num">{day.avoidedKwh != null ? formatKwhPrecise(day.avoidedKwh) : "—"}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </details>
    </div>
  );
}
