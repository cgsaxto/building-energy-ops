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
export async function getJson<T>(path: string): Promise<T> {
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
  return (await response.json()) as T;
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
