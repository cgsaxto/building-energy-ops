import { useQuery } from "@tanstack/react-query";
import { Link, useSearchParams } from "react-router";

import { getJson, type BuildingOverview, type Overview as OverviewData, type SlaStatus } from "../api";
import { count, formatDay, formatEur, formatKwh, roughKwh, versus } from "../format";

/**
 * The portfolio overview (UI-01): one sentence for what needs attention and what verified fixes save, then a row
 * per building. Estimated and indicative savings are never added together (ADR-0014).
 */
export function Overview() {
  const [params, setParams] = useSearchParams();
  const from = params.get("from") ?? "";
  const to = params.get("to") ?? "";
  const query = new URLSearchParams(Object.entries({ from, to }).filter(([, v]) => v)).toString();
  const overview = useQuery({
    queryKey: ["overview", from, to],
    queryFn: () => getJson<OverviewData>(`/api/v1/overview${query ? `?${query}` : ""}`),
  });

  function setPeriod(next: { from?: string; to?: string }) {
    const merged = new URLSearchParams(params);
    Object.entries(next).forEach(([k, v]) => (v ? merged.set(k, v) : merged.delete(k)));
    setParams(merged, { replace: true });
  }

  if (overview.isPending) {
    return <p className="muted">Loading the overview…</p>;
  }
  if (overview.isError) {
    return (
      <section className="page">
        <h1>Overview</h1>
        <p role="alert">The overview couldn't be loaded: {overview.error.message}</p>
      </section>
    );
  }
  const data = overview.data;
  return (
    <section className="page overview">
      <h1 className="headline">{headline(data.totals)}</h1>
      <form className="period" onSubmit={(e) => e.preventDefault()} aria-label="Period">
        <label>
          From <input type="date" value={data.from} max={data.to} onChange={(e) => setPeriod({ from: e.target.value, to: data.to })} />
        </label>
        <label>
          To <input type="date" value={data.to} min={data.from} onChange={(e) => setPeriod({ from: data.from, to: e.target.value })} />
        </label>
        {(from || to) && (
          <button type="button" className="quiet" onClick={() => setPeriod({ from: "", to: "" })}>
            Show the latest 30 days
          </button>
        )}
      </form>
      <p className="muted period-note">
        Consumption from {formatDay(data.from)} to {formatDay(data.to)}. Cases and savings as of today.
      </p>
      {data.buildings.length === 0 ? (
        <p>No buildings are assigned to you yet. The energy manager assigns buildings to facility managers.</p>
      ) : (
        <BuildingTable buildings={data.buildings} />
      )}
    </section>
  );
}

export function headline(totals: BuildingOverview): string {
  const open = totals.openCases.total;
  const breached = totals.openCases.bySla.BREACHED ?? 0;
  const attention =
    open === 0
      ? "No cases need attention."
      : `${count(open, "case")} need${open === 1 ? "s" : ""} attention` +
        (breached ? `, ${breached} past ${breached === 1 ? "its" : "their"} deadline.` : ".");
  const { estimated, indicative } = totals.savings;
  let savings: string;
  if (estimated.cases === 0 && indicative.cases === 0) {
    savings = totals.verifiedCases ? "Verified fixes have no savings estimate yet." : "No fix has been verified yet.";
  } else if (estimated.cases && indicative.cases) {
    savings = `Verified fixes save an estimated ${roughKwh(estimated.annualKwh)} a year, and an indicative ${roughKwh(indicative.annualKwh)} more.`;
  } else if (estimated.cases) {
    savings = `Verified fixes save an estimated ${roughKwh(estimated.annualKwh)} a year.`;
  } else {
    savings = `Verified fixes save an indicative ${roughKwh(indicative.annualKwh)} a year.`;
  }
  return `${attention} ${savings}`;
}

const SLA_ORDER: SlaStatus[] = ["BREACHED", "DUE_TODAY", "DUE_SOON", "ON_TRACK"];
const SLA_LABEL: Record<SlaStatus, string> = {
  BREACHED: "Overdue",
  DUE_TODAY: "Due today",
  DUE_SOON: "Due soon",
  ON_TRACK: "On track",
  NONE: "Fix in verification",
};
const SLA_ICON: Partial<Record<SlaStatus, string>> = { BREACHED: "!", DUE_TODAY: "◷", DUE_SOON: "◷" };

function BuildingTable({ buildings }: { buildings: BuildingOverview[] }) {
  return (
    <div className="table-wrap">
      <table className="buildings">
        <caption className="visually-hidden">Buildings: consumption, open cases and savings</caption>
        <thead>
          <tr>
            <th scope="col">Building</th>
            <th scope="col" className="num">Consumption</th>
            <th scope="col">Non-working days against expected</th>
            <th scope="col">Open cases</th>
            <th scope="col" className="num">Verified</th>
            <th scope="col" className="num">Estimated saving a year</th>
            <th scope="col" className="num">Indicative saving a year</th>
          </tr>
        </thead>
        <tbody>
          {buildings.map((b) => (
            <tr key={b.code}>
              <th scope="row">
                <Link className="code" to={`/buildings/${b.code}`}>
                  {b.code}
                </Link>
                <span className="name">{b.name}</span>
              </th>
              <td className="num">{b.consumption.daysWithReadings ? formatKwh(b.consumption.actualKwh) : "No readings"}</td>
              <td>
                <Versus building={b} />
              </td>
              <td>
                <OpenCases building={b} />
              </td>
              <td className="num">{b.verifiedCases}</td>
              <td className="num">
                <Saving group={b.savings.estimated} />
              </td>
              <td className="num">
                <Saving group={b.savings.indicative} />
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

/**
 * Actual against expected over the days that have both, as a bar with the expectation marked. Expected
 * consumption comes from detection, which judges non-working days only, so this is weekends and holidays.
 */
function Versus({ building }: { building: BuildingOverview }) {
  const c = building.consumption;
  if (!c.comparedDays || c.expectedKwhCompared <= 0) {
    return <span className="muted">No expectation yet</span>;
  }
  const ratio = c.actualKwhCompared / c.expectedKwhCompared;
  const scale = Math.max(ratio, 1) * 1.1;
  return (
    <span className="versus" title={`${formatKwh(c.actualKwhCompared)} against ${formatKwh(c.expectedKwhCompared)} expected, over ${c.comparedDays} non-working days`}>
      <span className="bar" aria-hidden="true">
        <span className="actual" style={{ width: `${(ratio / scale) * 100}%` }} />
        <span className="expected" style={{ left: `${(1 / scale) * 100}%` }} />
      </span>
      <span>{versus(c.actualKwhCompared, c.expectedKwhCompared)}</span>
      <span className="muted days">{count(c.comparedDays, "day").toLowerCase()}</span>
    </span>
  );
}

function OpenCases({ building }: { building: BuildingOverview }) {
  const open = building.openCases;
  if (open.total === 0) {
    return <span className="muted">None</span>;
  }
  return (
    <ul className="sla">
      {SLA_ORDER.concat("NONE")
        .filter((s) => open.bySla[s])
        .map((s) => (
          <li key={s} className={`sla-${s.toLowerCase()}`}>
            {SLA_ICON[s] && <span aria-hidden="true">{SLA_ICON[s]} </span>}
            {open.bySla[s]} {SLA_LABEL[s].toLowerCase()}
          </li>
        ))}
    </ul>
  );
}

function Saving({ group }: { group: { cases: number; annualKwh: number; annualEur: number } }) {
  if (!group.cases) {
    return <span className="muted">—</span>;
  }
  return (
    <span className="saving">
      {formatKwh(group.annualKwh)}
      {group.annualEur > 0 && <span className="muted">{formatEur(group.annualEur)}</span>}
    </span>
  );
}
