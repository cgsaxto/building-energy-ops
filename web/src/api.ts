import { currentUser, signIn } from "./auth";

export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly detail: string,
  ) {
    super(detail);
  }
}

/** GET a core-api resource with the staff token; a 401 sends the user to sign in again. */
async function authorised(path: string): Promise<Response> {
  const user = await currentUser();
  if (!user) {
    await signIn();
    throw new ApiError(401, "Signing in");
  }
  const response = await fetch(path, { headers: { Authorization: `Bearer ${user.access_token}` } });
  if (response.status === 401) {
    await signIn();
    throw new ApiError(401, "Your session ended. Signing in again.");
  }
  if (!response.ok) {
    // core-api answers with RFC 9457 Problem Details.
    const problem = await response.json().catch(() => null);
    throw new ApiError(response.status, problem?.detail ?? `The request failed (${response.status}).`);
  }
  return response;
}

export async function getJson<T>(path: string): Promise<T> {
  return (await (await authorised(path)).json()) as T;
}

/**
 * Downloads a file the API serves with the staff token: a plain link can't carry the token, so the file is
 * fetched and handed to the browser to save under core-api's filename (Content-Disposition) or the given one.
 */
export async function download(path: string, fallbackName: string): Promise<void> {
  const response = await authorised(path);
  const disposition = response.headers.get("Content-Disposition") ?? "";
  const name = /filename="?([^";]+)"?/.exec(disposition)?.[1] ?? fallbackName;
  const url = URL.createObjectURL(await response.blob());
  try {
    const a = document.createElement("a");
    a.href = url;
    a.download = name;
    document.body.append(a);
    a.click();
    a.remove();
  } finally {
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
}

export interface Me {
  subject: string;
  username: string;
  roles: string[];
}

export type SlaStatus = "ON_TRACK" | "DUE_SOON" | "DUE_TODAY" | "BREACHED" | "NONE";

export interface SavingsGroup {
  cases: number;
  annualKwh: number;
  annualEur: number;
  annualKgCo2: number;
}

export interface BuildingOverview {
  code: string | null;
  name: string | null;
  consumption: {
    actualKwh: number;
    daysWithReadings: number;
    completeDays: number;
    comparedDays: number;
    actualKwhCompared: number;
    expectedKwhCompared: number;
  };
  openCases: { total: number; bySla: Partial<Record<SlaStatus, number>>; bySeverity: Record<string, number> };
  verifiedCases: number;
  savings: { estimated: SavingsGroup; indicative: SavingsGroup };
}

export interface Overview {
  from: string;
  to: string;
  totals: BuildingOverview;
  buildings: BuildingOverview[];
}

export interface BuildingView {
  code: string;
  name: string;
  eircode: string | null;
  floorAreaM2: number | null;
  latitude: number | null;
  longitude: number | null;
  stationId: string | null;
  openingTime: string | null;
  closingTime: string | null;
  meters: { mprn: string; serialNumber: string | null }[];
  facilityManagers: string[];
}

export type Granularity = "hour" | "day";

/** One hour or local day of a building (GET /api/v1/buildings/{code}/consumption). */
export interface ConsumptionPoint {
  start: string;
  localDate: string;
  localHour: number | null;
  dayType: "WORKING" | "NON_WORKING";
  plannedActivity: boolean;
  actualKwh: number | null;
  complete: boolean;
  expectedKwh: number | null;
  lowerKwh: number | null;
  upperKwh: number | null;
  lowConfidence: boolean | null;
}

export interface Consumption {
  building: string;
  from: string;
  to: string;
  granularity: Granularity;
  timezone: string;
  meters: number;
  points: ConsumptionPoint[];
}

/** Roles that may read hourly consumption (threat model T5: hours show when a building is empty). */
export const HOURLY_ROLES = ["ENERGY_MANAGER", "FACILITY_MANAGER"];

export type CaseState = "OPEN" | "ASSIGNED" | "INVESTIGATING" | "MONITORING" | "VERIFIED" | "CLOSED" | "DISMISSED";

export interface Person {
  username: string;
  displayName: string | null;
}

/** GET /api/v1/cases items, and the head of a case's detail. */
export interface CaseView {
  reference: string;
  type: string;
  state: CaseState;
  severity: string;
  building: string;
  mprn: string | null;
  assignee: Person | null;
  openedAt: string;
  sla: { acknowledgeBy: string | null; resolveBy: string | null; status: SlaStatus };
  acknowledgedAt: string | null;
  resolution: { rootCause: string; rootCauseNote: string | null; actionTaken: string; resolvedAt: string } | null;
  dismissal: { reason: string; note: string | null } | null;
  reopenCount: number;
  extensions: number;
  unverified: boolean;
  version: number;
}

export interface CasePage {
  items: CaseView[];
  nextCursor: string | null;
}

export interface Occurrence {
  source: string;
  firstDay: string;
  lastDay: string;
  evidenceDays: string[];
  unassessedDays: string[];
  excessKwh: number | null;
  estCostEurPerWeek: number | null;
  findingType: string | null;
  detectedAt: string;
}

export interface HistoryEntry {
  kind: string;
  from: string | null;
  to: string | null;
  actor: Person | null;
  details: Record<string, unknown> | null;
  at: string;
}

export interface VerificationDay {
  date: string;
  period: "FAULT" | "REPORTING";
  complete: boolean;
  actualKwh: number | null;
  expectedKwh: number | null;
  excessKwh: number | null;
  avoidedKwh: number | null;
}

export interface Verification {
  id: string;
  status: "SCHEDULED" | "RUNNING" | "COMPLETED" | "STALE" | "FAILED" | "DEFERRED";
  reportingFrom: string;
  reportingTo: string;
  extensions: number;
  completedAt: string | null;
  recoveryOutcome: string | null;
  savingsStatus: "ESTIMATED" | "INDICATIVE" | "NOT_ESTIMABLE" | null;
  savingsReason: string | null;
  faultDaysUsed: number | null;
  faultExcessKwhPerDay: number | null;
  reportingExcessKwhPerDay: number | null;
  avoidedKwh: number | null;
  avoidedCiLowKwh: number | null;
  avoidedCiHighKwh: number | null;
  avoidedEur: number | null;
  avoidedKgCo2: number | null;
  annualKwh: number | null;
  annualEur: number | null;
  annualKgCo2: number | null;
  cvRmse: number | null;
  lowConfidence: boolean | null;
  weatherAdjusted: boolean | null;
  failureReason: string | null;
  deferralReason: string | null;
  days: VerificationDay[];
}

export interface CaseDetail extends CaseView {
  occurrences: Occurrence[];
  history: HistoryEntry[];
  comments: { id: string; author: Person | null; body: string; at: string }[];
  consumption: {
    date: string;
    dayType: "WORKING" | "NON_WORKING";
    plannedActivity: boolean;
    actualKwh: number | null;
    complete: boolean;
    expectedKwh: number | null;
  }[];
  verifications: Verification[];
}

/** GET /api/v1/cases/{reference}/reports: a case's verification reports (VER-07), newest first. */
export interface ReportView {
  verificationId: string;
  generatedAt: string;
  sha256: string;
  sizeBytes: number;
  href: string;
}
