import { useInfiniteQuery, useMutation, useQuery } from "@tanstack/react-query";
import { Link, useParams, useSearchParams } from "react-router";

import {
  download,
  getJson,
  type BuildingView,
  type CaseDetail,
  type CasePage,
  type CaseState,
  type CaseView,
  type ConsumptionPoint,
  type Me,
  type ReportView,
  type Verification,
} from "../api";
import { BeforeAfterChart } from "../charts/BeforeAfterChart";
import { ConsumptionChart } from "../charts/ConsumptionChart";
import {
  caseState,
  caseType,
  dismissReason,
  historyKind,
  RECOVERY,
  rootCause,
  SAVINGS_REASON,
  sentence,
  SLA_ICON,
  SLA_LABEL,
} from "../cases";
import { formatDay, formatEur, formatKwh } from "../format";

const ACTIVE: CaseState[] = ["OPEN", "ASSIGNED", "INVESTIGATING", "MONITORING", "VERIFIED"];
const FINISHED: CaseState[] = ["CLOSED", "DISMISSED"];
const SHOW = { active: ACTIVE, finished: FINISHED, all: [] as CaseState[] };
type Show = keyof typeof SHOW;

const dateTime = new Intl.DateTimeFormat("en-IE", {
  day: "numeric",
  month: "short",
  year: "numeric",
  hour: "2-digit",
  minute: "2-digit",
  timeZone: "Europe/Dublin",
});
const formatInstant = (iso: string) => dateTime.format(new Date(iso));
const person = (p: { username: string; displayName: string | null } | null) => (p ? (p.displayName ?? p.username) : "");

/** The cases the caller may see, newest first: active by default, filtered by building or "mine". */
export function Cases() {
  const [params, setParams] = useSearchParams();
  const show = (params.get("show") as Show | null) ?? "active";
  const building = params.get("building") ?? "";
  const mine = params.get("mine") === "true";
  const me = useQuery({ queryKey: ["me"], queryFn: () => getJson<Me>("/api/v1/me") });
  const buildings = useQuery({ queryKey: ["buildings"], queryFn: () => getJson<BuildingView[]>("/api/v1/buildings") });
  const actor = !!me.data?.roles.some((r) => r === "ENERGY_MANAGER" || r === "FACILITY_MANAGER");

  const cases = useInfiniteQuery({
    queryKey: ["cases", show, building, mine],
    initialPageParam: "",
    queryFn: ({ pageParam }) => {
      const q = new URLSearchParams();
      (SHOW[show] ?? ACTIVE).forEach((s) => q.append("state", s));
      if (building) q.set("building", building);
      if (mine) q.set("mine", "true");
      if (pageParam) q.set("cursor", pageParam);
      const query = q.toString();
      return getJson<CasePage>(`/api/v1/cases${query ? `?${query}` : ""}`);
    },
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });

  function set(next: Record<string, string>) {
    const merged = new URLSearchParams(params);
    Object.entries(next).forEach(([k, v]) => (v ? merged.set(k, v) : merged.delete(k)));
    setParams(merged, { replace: true });
  }

  const items = cases.data?.pages.flatMap((p) => p.items) ?? [];
  return (
    <section className="page cases">
      <h1>Cases</h1>
      <form className="period" aria-label="Filters" onSubmit={(e) => e.preventDefault()}>
        <fieldset className="toggle">
          <legend className="visually-hidden">Which cases</legend>
          {(
            [
              ["active", "Active"],
              ["finished", "Closed or dismissed"],
              ["all", "All"],
            ] as const
          ).map(([value, text]) => (
            <label key={value} className={show === value ? "on" : ""}>
              <input type="radio" name="show" value={value} checked={show === value} onChange={() => set({ show: value === "active" ? "" : value })} />
              {text}
            </label>
          ))}
        </fieldset>
        <label>
          Building
          <select value={building} onChange={(e) => set({ building: e.target.value })}>
            <option value="">All buildings</option>
            {buildings.data?.map((b) => (
              <option key={b.code} value={b.code}>
                {b.code} {b.name}
              </option>
            ))}
          </select>
        </label>
        {actor && (
          <label className="check">
            <input type="checkbox" checked={mine} onChange={(e) => set({ mine: e.target.checked ? "true" : "" })} />
            Assigned to me
          </label>
        )}
      </form>

      {cases.isPending ? (
        <p className="muted">Loading cases…</p>
      ) : cases.isError ? (
        <p role="alert">The cases couldn't be loaded: {cases.error.message}</p>
      ) : items.length === 0 ? (
        <p className="empty">No cases match these filters.</p>
      ) : (
        <>
          <div className="table-wrap">
            <table className="buildings case-list">
              <thead>
                <tr>
                  <th scope="col">Case</th>
                  <th scope="col">Building</th>
                  <th scope="col">State</th>
                  <th scope="col">Deadline</th>
                  <th scope="col">Assignee</th>
                  <th scope="col">Opened</th>
                </tr>
              </thead>
              <tbody>
                {items.map((c) => (
                  <tr key={c.reference}>
                    <th scope="row">
                      <Link className="code" to={`/cases/${c.reference}`}>
                        {c.reference}
                      </Link>
                      <span className="name">
                        {caseType(c.type)} · {sentence(c.severity)}
                      </span>
                    </th>
                    <td>
                      <Link to={`/buildings/${c.building}`}>{c.building}</Link>
                    </td>
                    <td>{caseState(c.state)}</td>
                    <td>
                      <Deadline c={c} />
                    </td>
                    <td>{person(c.assignee) || <span className="muted">Unassigned</span>}</td>
                    <td>{formatDay(c.openedAt.slice(0, 10))}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {cases.hasNextPage && (
            <button type="button" className="quiet more" disabled={cases.isFetchingNextPage} onClick={() => cases.fetchNextPage()}>
              {cases.isFetchingNextPage ? "Loading…" : "Show more"}
            </button>
          )}
        </>
      )}
    </section>
  );
}

/** The SLA in words, with an icon for the states that need action (never colour alone). */
function Deadline({ c }: { c: CaseView }) {
  const s = c.sla.status;
  if (s === "NONE") return <span className="muted">Met</span>;
  const due = c.state === "INVESTIGATING" ? c.sla.resolveBy : c.sla.acknowledgeBy;
  const what = c.state === "INVESTIGATING" ? "Resolve" : "Acknowledge";
  return (
    <span className={`sla-${s.toLowerCase()}`}>
      {SLA_ICON[s] && <span aria-hidden="true">{SLA_ICON[s]} </span>}
      {SLA_LABEL[s]}
      {due && (
        <span className="muted due">
          {" "}
          · {what} by {formatDay(due)}
        </span>
      )}
    </span>
  );
}

/**
 * One case (UI-03): what was detected and when, what was done, and whether it worked: the verification's
 * before/after chart, its recovery result and the saving with its label (ADR-0014). Read-only: the workflow's
 * actions are in the API (CASE-03..07).
 */
export function Case() {
  const { reference = "" } = useParams();
  const detail = useQuery({
    queryKey: ["case", reference],
    queryFn: () => getJson<CaseDetail>(`/api/v1/cases/${encodeURIComponent(reference)}`),
  });
  if (detail.isPending) return <p className="muted">Loading the case…</p>;
  if (detail.isError) {
    return (
      <section className="page">
        <h1>{reference}</h1>
        <p role="alert">{detail.error.message}</p>
        <Link to="/cases">All cases</Link>
      </section>
    );
  }
  const c = detail.data;
  const latest = c.verifications[0];
  const shown = c.verifications.find((v) => v.status === "COMPLETED" && v.days.length > 0);
  return (
    <section className="page case">
      <p className="crumb">
        <Link to="/cases">Cases</Link>
      </p>
      <h1>
        {c.reference} <span className="name">{caseType(c.type)}</span>
      </h1>
      <p className="muted facts">
        <Link to={`/buildings/${c.building}`}>{c.building}</Link>
        {c.mprn && ` · meter ${c.mprn}`} · {sentence(c.severity)} severity · opened {formatInstant(c.openedAt)}
        {c.reopenCount > 0 && ` · reopened ${c.reopenCount === 1 ? "once" : `${c.reopenCount} times`}`}
      </p>

      <dl className="case-facts">
        <div>
          <dt>State</dt>
          <dd>
            {caseState(c.state)}
            {c.unverified && " (without verification)"}
          </dd>
        </div>
        <div>
          <dt>Deadline</dt>
          <dd>
            <Deadline c={c} />
          </dd>
        </div>
        <div>
          <dt>Assignee</dt>
          <dd>{person(c.assignee) || "Unassigned"}</dd>
        </div>
        {c.resolution && (
          <div className="wide">
            <dt>Fix</dt>
            <dd>
              <strong>{rootCause(c.resolution.rootCause)}</strong>, resolved {formatInstant(c.resolution.resolvedAt)}. {c.resolution.actionTaken}
              {c.resolution.rootCauseNote && <span className="muted"> {c.resolution.rootCauseNote}</span>}
            </dd>
          </div>
        )}
        {c.dismissal && (
          <div className="wide">
            <dt>Dismissed</dt>
            <dd>
              {dismissReason(c.dismissal.reason)}
              {c.dismissal.note && `: ${c.dismissal.note}`}
            </dd>
          </div>
        )}
      </dl>

      <h2>Did the fix work?</h2>
      {latest ? <VerificationResult v={latest} /> : <p className="muted">Verification starts once the case is resolved.</p>}
      <Reports reference={c.reference} verifications={c.verifications} />
      {shown && (
        <>
          <h3 className="chart-title">
            Before and after the fix{shown !== latest && <span className="muted"> (the last completed verification)</span>}
          </h3>
          <BeforeAfterChart days={shown.days} />
        </>
      )}

      {c.consumption.length > 0 && (
        <>
          <h2>Around the detection</h2>
          <p className="muted">
            Daily consumption from a week before the first detected day to a week after the last, against detection's
            expectation.
          </p>
          <ConsumptionChart points={contextPoints(c)} granularity="day" />
        </>
      )}

      <h2>Detections</h2>
      <ul className="occurrences">
        {c.occurrences.map((o) => (
          <li key={o.detectedAt}>
            <strong>
              {o.firstDay === o.lastDay ? formatDay(o.firstDay) : `${formatDay(o.firstDay)} to ${formatDay(o.lastDay)}`}
            </strong>
            {o.excessKwh != null && ` · ${formatKwh(o.excessKwh)} above expected`}
            {o.estCostEurPerWeek != null && ` · about ${formatEur(o.estCostEurPerWeek)} a week`}
            {o.findingType && ` · ${sentence(o.findingType)}`}
            {o.unassessedDays.length > 0 && (
              <span className="muted">
                {" "}
                · {o.unassessedDays.map(formatDay).join(", ")} couldn't be judged (incomplete data)
              </span>
            )}
            <span className="muted"> · detected {formatInstant(o.detectedAt)}</span>
          </li>
        ))}
      </ul>

      <h2>History</h2>
      <ol className="history">
        {c.history.map((h, i) => (
          <li key={`${h.at}-${i}`}>
            <time dateTime={h.at}>{formatInstant(h.at)}</time>
            <span>
              <strong>{historyKind(h.kind)}</strong>
              {h.actor && ` by ${person(h.actor)}`}
              {h.to && h.from !== h.to && <span className="muted"> · now {caseState(h.to).toLowerCase()}</span>}
            </span>
          </li>
        ))}
      </ol>

      {c.comments.length > 0 && (
        <>
          <h2>Comments</h2>
          <ul className="comments">
            {c.comments.map((m) => (
              <li key={m.id}>
                <p className="muted">
                  {person(m.author)} · {formatInstant(m.at)}
                </p>
                <p>{m.body}</p>
              </li>
            ))}
          </ul>
        </>
      )}
    </section>
  );
}

/** The case's daily context in the building chart's shape (days carry no band). */
function contextPoints(c: CaseDetail): ConsumptionPoint[] {
  return c.consumption.map((d) => ({
    start: d.date,
    localDate: d.date,
    localHour: null,
    dayType: d.dayType,
    plannedActivity: d.plannedActivity,
    actualKwh: d.actualKwh,
    complete: d.complete,
    expectedKwh: d.expectedKwh,
    lowerKwh: null,
    upperKwh: null,
    lowConfidence: null,
  }));
}

const STATUS_TEXT: Record<string, string> = {
  SCHEDULED: "Waiting for the reporting period to end",
  RUNNING: "Being analysed",
  STALE: "Re-running: readings in its period were revised",
  FAILED: "The analysis failed",
};

/** The latest verification: recovery (a status, in words and an icon) and the saving with its label. */
function VerificationResult({ v }: { v: Verification }) {
  const period = `${formatDay(v.reportingFrom)} to ${formatDay(v.reportingTo)}`;
  if (v.status === "DEFERRED") {
    return (
      <div className="verdict neutral">
        <p className="status">
          <span aria-hidden="true">◷ </span>Verification deferred
        </p>
        <p>{v.deferralReason}</p>
      </div>
    );
  }
  if (v.status !== "COMPLETED" || !v.recoveryOutcome) {
    return (
      <div className="verdict neutral">
        <p className="status">
          <span aria-hidden="true">◷ </span>
          {STATUS_TEXT[v.status] ?? sentence(v.status)}
        </p>
        <p className="muted">
          Reporting period {period}
          {v.failureReason && `. ${v.failureReason}`}
        </p>
      </div>
    );
  }
  const r = RECOVERY[v.recoveryOutcome] ?? { label: sentence(v.recoveryOutcome), tone: "neutral", meaning: "" };
  const icon = { good: "✓", warning: "!", critical: "✕", neutral: "◷" }[r.tone];
  return (
    <div className={`verdict ${r.tone}`}>
      <p className="status">
        <span aria-hidden="true">{icon} </span>
        {r.label}
      </p>
      <p>
        {r.meaning} <span className="muted">Reporting period {period}; verified {formatInstant(v.completedAt ?? "")}.</span>
      </p>
      <Savings v={v} />
      {v.lowConfidence && <p className="muted">The building's baseline fits its history poorly, so treat this result with care.</p>}
    </div>
  );
}

function Savings({ v }: { v: Verification }) {
  if (v.savingsStatus === "NOT_ESTIMABLE" || !v.savingsStatus) {
    return (
      <p className="saving-line">
        <span className="label-chip">Saving not estimable</span>{" "}
        {(v.savingsReason && SAVINGS_REASON[v.savingsReason]) ?? sentence(v.savingsReason ?? "")}
      </p>
    );
  }
  const estimated = v.savingsStatus === "ESTIMATED";
  return (
    <div className="saving-block">
      <p className="saving-line">
        <span className="label-chip">{estimated ? "Estimated saving" : "Indicative saving"}</span>{" "}
        {estimated
          ? "Enough fault days to estimate the saving with a 90 % interval."
          : `Based on ${v.faultDaysUsed ?? "a few"} fault ${v.faultDaysUsed === 1 ? "day" : "days"}: a point estimate, too little to claim an interval.`}
      </p>
      <dl className="figures">
        <div>
          <dt>Avoided over the reporting period</dt>
          <dd>
            {v.avoidedKwh != null ? formatKwh(v.avoidedKwh) : "—"}
            {estimated && v.avoidedCiLowKwh != null && v.avoidedCiHighKwh != null && (
              <span className="muted"> (90 %: {formatKwh(v.avoidedCiLowKwh).replace(" kWh", "")}–{formatKwh(v.avoidedCiHighKwh)})</span>
            )}
          </dd>
        </div>
        <div>
          <dt>A year, if the fault had stayed</dt>
          <dd>
            {v.annualKwh != null ? formatKwh(v.annualKwh) : "—"}
            <span className="muted">
              {v.annualEur != null && ` · ${formatEur(v.annualEur)}`}
              {v.annualKgCo2 != null && ` · ${formatKwh(v.annualKgCo2).replace("kWh", "kg CO₂")}`}
            </span>
          </dd>
        </div>
      </dl>
    </div>
  );
}

/**
 * The case's verification reports (VER-07): each a PDF stored when its verification completed, with the SHA-256
 * it is checked against. A verification analysed moments ago may not have its report yet.
 */
function Reports({ reference, verifications }: { reference: string; verifications: Verification[] }) {
  const reports = useQuery({
    queryKey: ["reports", reference],
    queryFn: () => getJson<ReportView[]>(`/api/v1/cases/${encodeURIComponent(reference)}/reports`),
  });
  const save = useMutation({
    mutationFn: (r: ReportView) => download(r.href, `${reference}-verification.pdf`),
  });
  const reportable = verifications.some((v) => (v.status === "COMPLETED" || v.status === "STALE") && v.days.length > 0);
  if (reports.isPending || reports.isError || (!reports.data.length && !reportable)) {
    return null;
  }
  if (!reports.data.length) {
    return <p className="muted reports">The verification report is being prepared.</p>;
  }
  const byId = new Map(verifications.map((v) => [v.id, v]));
  return (
    <div className="reports">
      <h3 className="chart-title">{reports.data.length === 1 ? "Verification report" : "Verification reports"}</h3>
      <ul>
        {reports.data.map((r, i) => {
          const v = byId.get(r.verificationId);
          const outcome = v?.recoveryOutcome ? (RECOVERY[v.recoveryOutcome]?.label ?? sentence(v.recoveryOutcome)) : "";
          return (
            <li key={r.verificationId}>
              <button type="button" className={i === 0 ? "primary" : "quiet"} disabled={save.isPending} onClick={() => save.mutate(r)}>
                Download the PDF{v && `: ${formatDay(v.reportingFrom)} to ${formatDay(v.reportingTo)}`}
              </button>
              <span className="muted">
                {outcome && `${outcome} · `}made {formatInstant(r.generatedAt)} · {Math.max(1, Math.round(r.sizeBytes / 1024))} KB ·{" "}
                <span title={r.sha256}>SHA-256 {r.sha256.slice(0, 12)}…</span>
              </span>
            </li>
          );
        })}
      </ul>
      {save.isError && <p role="alert">The report couldn't be downloaded: {save.error.message}</p>}
    </div>
  );
}
