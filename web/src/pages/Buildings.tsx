import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { Link, useParams, useSearchParams } from "react-router";

import { getJson, HOURLY_ROLES, type BuildingView, type Consumption, type Granularity, type Me } from "../api";
import { ConsumptionChart } from "../charts/ConsumptionChart";
import { formatDay, formatKwh } from "../format";

/** The buildings the caller may see (energy managers and viewers: all; facility managers: their own). */
export function Buildings() {
  const buildings = useQuery({ queryKey: ["buildings"], queryFn: () => getJson<BuildingView[]>("/api/v1/buildings") });
  if (buildings.isPending) return <p className="muted">Loading buildings…</p>;
  if (buildings.isError) return <p role="alert">The buildings couldn't be loaded: {buildings.error.message}</p>;
  return (
    <section className="page">
      <h1>Buildings</h1>
      {buildings.data.length === 0 ? (
        <p>No buildings are assigned to you yet. The energy manager assigns buildings to facility managers.</p>
      ) : (
        <div className="table-wrap">
          <table className="buildings">
            <thead>
              <tr>
                <th scope="col">Building</th>
                <th scope="col">Opening hours</th>
                <th scope="col" className="num">Floor area</th>
                <th scope="col" className="num">Meters</th>
                <th scope="col">Facility manager</th>
              </tr>
            </thead>
            <tbody>
              {buildings.data.map((b) => (
                <tr key={b.code}>
                  <th scope="row">
                    <Link className="code" to={`/buildings/${b.code}`}>
                      {b.code}
                    </Link>
                    <span className="name">{b.name}</span>
                  </th>
                  <td>{hours(b)}</td>
                  <td className="num">{b.floorAreaM2 != null ? `${b.floorAreaM2.toLocaleString("en-IE")} m²` : "—"}</td>
                  <td className="num">{b.meters.length}</td>
                  <td>{b.facilityManagers.join(", ") || <span className="muted">None assigned</span>}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}

const hours = (b: BuildingView) =>
  b.openingTime && b.closingTime ? `${b.openingTime.slice(0, 5)} to ${b.closingTime.slice(0, 5)}` : "—";

/**
 * One building (UI-02): actual against expected, by hour or by day. The period and granularity live in the
 * address; without them core-api returns the latest 14 days by hour (90 by day) up to the last readings.
 * Viewers get days only (threat model T5).
 */
export function Building() {
  const { code = "" } = useParams();
  const [params, setParams] = useSearchParams();
  const me = useQuery({ queryKey: ["me"], queryFn: () => getJson<Me>("/api/v1/me") });
  const hourly = !!me.data?.roles.some((r) => HOURLY_ROLES.includes(r));
  const by: Granularity = hourly && params.get("by") !== "day" ? "hour" : "day";
  const from = params.get("from") ?? "";
  const to = params.get("to") ?? "";

  const building = useQuery({
    queryKey: ["building", code],
    queryFn: () => getJson<BuildingView>(`/api/v1/buildings/${encodeURIComponent(code)}`),
  });
  const query = new URLSearchParams({ granularity: by, ...(from && { from }), ...(to && { to }) });
  const consumption = useQuery({
    queryKey: ["consumption", code, by, from, to],
    queryFn: () => getJson<Consumption>(`/api/v1/buildings/${encodeURIComponent(code)}/consumption?${query}`),
    enabled: me.isSuccess,
    placeholderData: keepPreviousData, // refetch keeps the frame
  });

  function set(next: Record<string, string>) {
    const merged = new URLSearchParams(params);
    Object.entries(next).forEach(([k, v]) => (v ? merged.set(k, v) : merged.delete(k)));
    setParams(merged, { replace: true });
  }

  if (building.isError) {
    return (
      <section className="page">
        <h1>{code}</h1>
        <p role="alert">{building.error.message}</p>
        <Link to="/buildings">All buildings</Link>
      </section>
    );
  }
  const data = consumption.data;
  const total = data?.points.reduce((sum, p) => sum + (p.actualKwh ?? 0), 0) ?? 0;
  return (
    <section className="page building">
      <p className="crumb">
        <Link to="/buildings">Buildings</Link>
      </p>
      <h1>
        {code} <span className="name">{building.data?.name}</span>
      </h1>
      {building.data && (
        <p className="muted facts">
          {[
            hours(building.data) !== "—" ? `Open ${hours(building.data)} on working days` : "",
            `${building.data.meters.length} ${building.data.meters.length === 1 ? "meter" : "meters"}`,
            building.data.facilityManagers.length ? `Facility manager ${building.data.facilityManagers.join(", ")}` : "",
          ]
            .filter(Boolean)
            .join(" · ")}
          {" · "}
          <Link to={`/cases?building=${encodeURIComponent(code)}`}>Cases for this building</Link>
        </p>
      )}

      <form className="period" aria-label="Period" onSubmit={(e) => e.preventDefault()}>
        {hourly && (
          <fieldset className="toggle">
            <legend className="visually-hidden">Granularity</legend>
            {(["hour", "day"] as const).map((g) => (
              <label key={g} className={by === g ? "on" : ""}>
                <input
                  type="radio"
                  name="by"
                  value={g}
                  checked={by === g}
                  onChange={() => set({ by: g === "hour" ? "" : "day", from: "", to: "" })}
                />
                By {g}
              </label>
            ))}
          </fieldset>
        )}
        {data && (
          <>
            <label>
              From <input type="date" value={data.from} max={data.to} onChange={(e) => set({ from: e.target.value, to: data.to })} />
            </label>
            <label>
              To <input type="date" value={data.to} min={data.from} onChange={(e) => set({ from: data.from, to: e.target.value })} />
            </label>
          </>
        )}
        {(from || to) && (
          <button type="button" className="quiet" onClick={() => set({ from: "", to: "" })}>
            Show the latest {by === "hour" ? "14" : "90"} days
          </button>
        )}
      </form>
      <p className="muted period-note">
        {by === "hour" ? "By hour, at most 31 days." : "By day, at most 366 days."}
        {!hourly && " Hourly data is for energy and facility managers."}
      </p>

      {consumption.isError ? (
        <p role="alert">The consumption couldn't be loaded: {consumption.error.message}</p>
      ) : !data ? (
        <p className="muted">Loading consumption…</p>
      ) : (
        <div className={consumption.isFetching ? "refreshing" : ""}>
          <h2 className="chart-title">
            {formatKwh(total)} from {formatDay(data.from)} to {formatDay(data.to)}
          </h2>
          <ConsumptionChart points={data.points} granularity={data.granularity} />
        </div>
      )}
    </section>
  );
}
