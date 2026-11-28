import { scaleLinear } from "d3-scale";
import { area, line } from "d3-shape";
import { useLayoutEffect, useRef, useState, type KeyboardEvent, type PointerEvent } from "react";

import type { ConsumptionPoint, Granularity } from "../api";
import { formatDay, formatHour, formatKwhPrecise, formatWeekday } from "../format";
import { axisFormat, isolated, runs, thin } from "./geometry";

const HEIGHT = 320;
const M = { top: 26, right: 16, bottom: 30, left: 52 };
const TIP_WIDTH = 240; // .tooltip width in styles.css
const FALLBACK_WIDTH = 720; // before the first measurement, and in tests (no layout)

/**
 * Actual against expected for one building (UI-02). Actual is the one coloured series; expected is the neutral
 * reference line with its 95 % band (hours only: days get no band). Non-working days are shaded behind the plot;
 * planned activities are a strip above it. The legend lists only what the period contains. Expected values exist only where detection judged the day, which is
 * non-working days. Hover or arrow keys move a crosshair whose readout lists both series; a table view carries
 * every value without hovering.
 */
export function ConsumptionChart({ points, granularity }: { points: ConsumptionPoint[]; granularity: Granularity }) {
  const wrap = useRef<HTMLDivElement>(null);
  const width = useWidth(wrap);
  const [active, setActive] = useState<number | null>(null);

  const n = points.length;
  const x = scaleLinear()
    .domain([-0.5, n - 0.5])
    .range([M.left, width - M.right]);
  const max = Math.max(1, ...points.flatMap((p) => [p.actualKwh ?? 0, p.expectedKwh ?? 0, p.upperKwh ?? 0]));
  const y = scaleLinear()
    .domain([0, max])
    .nice(5)
    .range([HEIGHT - M.bottom, M.top]);
  const yTicks = y.ticks(5);
  const yLabel = axisFormat(y.domain()[1]);

  const hasActual = (p: ConsumptionPoint) => p.actualKwh != null;
  const hasExpected = (p: ConsumptionPoint) => p.expectedKwh != null;
  const hasBand = (p: ConsumptionPoint) => p.lowerKwh != null && p.upperKwh != null;
  const actualPath = line<ConsumptionPoint>()
    .defined(hasActual)
    .x((_, i) => x(i))
    .y((p) => y(p.actualKwh ?? 0))(points);
  const expectedPath = line<ConsumptionPoint>()
    .defined(hasExpected)
    .x((_, i) => x(i))
    .y((p) => y(p.expectedKwh ?? 0))(points);
  const bandPath = area<ConsumptionPoint>()
    .defined(hasBand)
    .x((_, i) => x(i))
    .y0((p) => y(p.lowerKwh ?? 0))
    .y1((p) => y(p.upperKwh ?? 0))(points);

  const xTicks = thin(
    points.flatMap((p, i) =>
      granularity === "hour"
        ? p.localHour === 0
          ? [i]
          : []
        : n <= 16 || new Date(`${p.localDate}T00:00:00Z`).getUTCDay() === 1
          ? [i]
          : [],
    ),
    width - M.left - M.right,
    76,
  );

  function moveTo(clientX: number) {
    const box = wrap.current?.getBoundingClientRect();
    if (!box || n === 0) return;
    setActive(Math.min(n - 1, Math.max(0, Math.round(x.invert(clientX - box.left)))));
  }
  function onKey(e: KeyboardEvent) {
    const step = { ArrowLeft: -1, ArrowRight: 1, Home: -n, End: n }[e.key];
    if (step === undefined) return;
    e.preventDefault();
    setActive((i) => Math.min(n - 1, Math.max(0, (i ?? n - 1) + step)));
  }

  const p = active == null ? null : points[active];
  const from = points[0]?.localDate;
  const to = points[n - 1]?.localDate;
  return (
    <div className="chart" ref={wrap}>
      <ul className="legend" aria-label="Legend">
        <li>
          <span className="key line actual" aria-hidden="true" /> Actual
        </li>
        <li>
          <span className="key line expected" aria-hidden="true" /> Expected
        </li>
        {points.some(hasBand) && (
          <li>
            <span className="key swatch band" aria-hidden="true" /> 95 % band
          </li>
        )}
        {points.some((q) => q.dayType === "NON_WORKING") && (
          <li>
            <span className="key swatch shade" aria-hidden="true" /> Non-working day
          </li>
        )}
        {points.some((q) => q.plannedActivity) && (
          <li>
            <span className="key strip" aria-hidden="true" /> Planned activity
          </li>
        )}
      </ul>
      <svg
        width={width}
        height={HEIGHT}
        role="img"
        aria-label={`Actual against expected consumption by ${granularity}, ${from ? formatDay(from) : ""} to ${to ? formatDay(to) : ""}`}
      >
        <g className="shade">
          {runs(points, (q) => q.dayType === "NON_WORKING").map(([a, b]) => (
            <rect key={a} x={x(a - 0.5)} y={M.top} width={x(b + 0.5) - x(a - 0.5)} height={HEIGHT - M.top - M.bottom} />
          ))}
        </g>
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
          <text x={M.left - 8} y={M.top - 12} textAnchor="end">
            kWh
          </text>
        </g>
        <g className="axis x">
          {xTicks.map((i) => (
            <g key={i} transform={`translate(${x(granularity === "hour" ? i - 0.5 : i)},${HEIGHT - M.bottom})`}>
              <line y2={5} />
              <text y={18} textAnchor={granularity === "hour" ? "start" : "middle"} dx={granularity === "hour" ? 3 : 0}>
                {formatWeekday(points[i].localDate)}
              </text>
            </g>
          ))}
        </g>
        <g className="activity">
          {runs(points, (q) => q.plannedActivity).map(([a, b]) => (
            <rect key={a} x={x(a - 0.5) + 1} y={M.top - 10} width={Math.max(4, x(b + 0.5) - x(a - 0.5) - 2)} height={6} rx={3} />
          ))}
        </g>
        {bandPath && <path className="band" d={bandPath} />}
        {expectedPath && <path className="series expected" d={expectedPath} />}
        {actualPath && <path className="series actual" d={actualPath} />}
        {isolated(points, hasExpected).map((i) => (
          <circle key={`e${i}`} className="dot expected" cx={x(i)} cy={y(points[i].expectedKwh ?? 0)} r={4} />
        ))}
        {isolated(points, hasActual).map((i) => (
          <circle key={`a${i}`} className="dot actual" cx={x(i)} cy={y(points[i].actualKwh ?? 0)} r={4} />
        ))}
        {p && active != null && (
          <g className="crosshair">
            <line x1={x(active)} x2={x(active)} y1={M.top} y2={HEIGHT - M.bottom} />
            {p.expectedKwh != null && <circle className="dot expected" cx={x(active)} cy={y(p.expectedKwh)} r={4} />}
            {p.actualKwh != null && <circle className="dot actual" cx={x(active)} cy={y(p.actualKwh)} r={4} />}
          </g>
        )}
        <rect
          className="hit"
          x={M.left}
          y={0}
          width={Math.max(0, width - M.left - M.right)}
          height={HEIGHT}
          tabIndex={0}
          aria-label="Chart readout: use the left and right arrow keys to move between points"
          onPointerMove={(e: PointerEvent) => moveTo(e.clientX)}
          onPointerLeave={() => setActive(null)}
          onFocus={() => setActive((i) => i ?? n - 1)}
          onBlur={() => setActive(null)}
          onKeyDown={onKey}
        />
      </svg>
      {p && active != null && (
        <div
          className="tooltip"
          role="status"
          style={{ left: x(active) + TIP_WIDTH + 24 > width ? x(active) - TIP_WIDTH - 12 : x(active) + 12, top: M.top }}
        >
          <Readout point={p} granularity={granularity} />
        </div>
      )}
      <p className="chart-note muted">
        Expected consumption comes from detection, which judges non-working days only; working days have none.
      </p>
      <details className="table-view">
        <summary>Show the data as a table</summary>
        <DataTable points={points} granularity={granularity} />
      </details>
    </div>
  );
}

/** "1.3–3.7 kWh" */
function range(low: number, high: number): string {
  return `${formatKwhPrecise(low).replace(" kWh", "")}–${formatKwhPrecise(high)}`;
}

function when(p: ConsumptionPoint, granularity: Granularity): string {
  return granularity === "hour" && p.localHour != null
    ? `${formatWeekday(p.localDate)}, ${formatHour(p.localHour)}`
    : formatDay(p.localDate);
}

function notes(p: ConsumptionPoint): string[] {
  return [
    p.dayType === "NON_WORKING" ? "Non-working day" : "",
    p.plannedActivity ? "Planned activity" : "",
    p.actualKwh != null && !p.complete ? "Incomplete data" : "",
    p.lowConfidence ? "Low-confidence baseline" : "",
  ].filter(Boolean);
}

function Readout({ point: p, granularity }: { point: ConsumptionPoint; granularity: Granularity }) {
  return (
    <>
      <p className="when">{when(p, granularity)}</p>
      <dl>
        <div>
          <dt>
            <span className="key line actual" aria-hidden="true" /> Actual
          </dt>
          <dd>{p.actualKwh != null ? formatKwhPrecise(p.actualKwh) : "No readings"}</dd>
        </div>
        <div>
          <dt>
            <span className="key line expected" aria-hidden="true" /> Expected
          </dt>
          <dd>{p.expectedKwh != null ? formatKwhPrecise(p.expectedKwh) : "Not judged"}</dd>
        </div>
        {p.lowerKwh != null && p.upperKwh != null && (
          <div>
            <dt>95 % band</dt>
            <dd>{range(p.lowerKwh, p.upperKwh)}</dd>
          </div>
        )}
      </dl>
      {notes(p).length > 0 && <p className="tags">{notes(p).join(" · ")}</p>}
    </>
  );
}

function DataTable({ points, granularity }: { points: ConsumptionPoint[]; granularity: Granularity }) {
  const kwh = (v: number | null) => (v == null ? "—" : formatKwhPrecise(v));
  return (
    <div className="table-scroll">
      <table className="data">
        <thead>
          <tr>
            <th scope="col">{granularity === "hour" ? "Hour" : "Day"}</th>
            <th scope="col" className="num">Actual</th>
            <th scope="col" className="num">Expected</th>
            {granularity === "hour" && <th scope="col" className="num">95 % band</th>}
            <th scope="col">Notes</th>
          </tr>
        </thead>
        <tbody>
          {points.map((p) => (
            <tr key={p.start}>
              <th scope="row">{when(p, granularity)}</th>
              <td className="num">{kwh(p.actualKwh)}</td>
              <td className="num">{kwh(p.expectedKwh)}</td>
              {granularity === "hour" && (
                <td className="num">
                  {p.lowerKwh != null && p.upperKwh != null ? range(p.lowerKwh, p.upperKwh) : "—"}
                </td>
              )}
              <td>{notes(p).join(", ")}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

/** The element's content width, followed as it resizes. */
function useWidth(ref: React.RefObject<HTMLElement | null>): number {
  const [width, setWidth] = useState(FALLBACK_WIDTH);
  useLayoutEffect(() => {
    const el = ref.current;
    if (!el || typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(([entry]) => {
      if (entry.contentRect.width > 0) setWidth(Math.floor(entry.contentRect.width));
    });
    observer.observe(el);
    return () => observer.disconnect();
  }, [ref]);
  return width;
}
