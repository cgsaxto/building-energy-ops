import type { SlaStatus } from "./api";

/** Words for the case workflow's codes (docs/case-lifecycle.md, docs/analytics.md §4). Unknown codes fall back to
 *  sentence case, so a new code shows up readable rather than breaking the page. */

export function sentence(code: string): string {
  const s = code.toLowerCase().replaceAll("_", " ");
  return s.charAt(0).toUpperCase() + s.slice(1);
}

const label = (table: Record<string, string>) => (code: string | null | undefined) =>
  code ? (table[code] ?? sentence(code)) : "";

export const caseType = label({
  NON_WORKING_DAY_HIGH_USAGE: "High usage on non-working days",
  AFTER_HOURS_BASELOAD_CREEP: "Night-time base load creeping up",
  DATA_QUALITY: "Meter data quality",
});

export const caseState = label({
  OPEN: "Open",
  ASSIGNED: "Assigned",
  INVESTIGATING: "Investigating",
  MONITORING: "Fixed, being verified",
  VERIFIED: "Verified",
  CLOSED: "Closed",
  DISMISSED: "Dismissed",
});

export const rootCause = label({
  HVAC_SCHEDULE: "HVAC schedule",
  HVAC_FAULT: "HVAC fault",
  LIGHTING_SCHEDULE: "Lighting schedule",
  EQUIPMENT_LEFT_ON: "Equipment left on",
  OCCUPANCY_CHANGE: "Occupancy change",
  METER_OR_DATA: "Meter or data",
  OTHER: "Other",
});

export const dismissReason = label({
  FALSE_POSITIVE: "False positive",
  EXPECTED_ACTIVITY: "Expected activity",
  DATA_ISSUE: "Data issue",
});

/** History entries as what happened: "Acknowledged", "Resolved". */
export const historyKind = label({
  OPENED: "Opened",
  ASSIGN: "Assigned",
  REASSIGNED: "Reassigned",
  ACKNOWLEDGE: "Acknowledged",
  RESOLVE: "Resolved",
  VERIFY: "Verified",
  REOPEN: "Reopened",
  EXTEND: "Verification extended",
  EXTENSIONS_EXHAUSTED: "Verification extensions used up",
  VERIFICATION_DEFERRED: "Verification deferred",
  CLOSE: "Closed",
  CLOSE_UNVERIFIED: "Closed without verification",
  DISMISS: "Dismissed",
  OCCURRENCE_ADDED: "Detected again",
  SLA_APPROACHING: "Deadline approaching",
  SLA_BREACHED: "Deadline missed",
});

export type Tone = "good" | "warning" | "critical" | "neutral";

/** Recovery outcomes: a status (icon and words, never colour alone) and what it means. */
export const RECOVERY: Record<string, { label: string; tone: Tone; meaning: string }> = {
  RECOVERED: {
    label: "Recovered",
    tone: "good",
    meaning: "Consumption after the fix is back within the normal range.",
  },
  PARTIALLY_RECOVERED: {
    label: "Partly recovered",
    tone: "warning",
    meaning: "The excess has at least halved, but consumption isn't back to normal.",
  },
  NOT_RECOVERED: { label: "Not recovered", tone: "critical", meaning: "The fault is still present." },
  WORSENED: { label: "Worse", tone: "critical", meaning: "Consumption is higher than during the fault." },
  INSUFFICIENT_DATA: {
    label: "Not enough data",
    tone: "neutral",
    meaning: "Too few complete days after the fix to judge; the reporting period is extended.",
  },
};

export const SAVINGS_REASON: Record<string, string> = {
  FAULT_NOT_RECOVERED: "Fault still present: no saving confirmed yet.",
  NO_VALID_BASELINE: "No valid normal baseline for this building yet.",
  NO_FAULT_DAYS: "No complete fault days to compare against.",
  INSUFFICIENT_DATA: "Not enough data after the fix.",
};

export const SLA_ORDER: SlaStatus[] = ["BREACHED", "DUE_TODAY", "DUE_SOON", "ON_TRACK"];
export const SLA_LABEL: Record<SlaStatus, string> = {
  BREACHED: "Overdue",
  DUE_TODAY: "Due today",
  DUE_SOON: "Due soon",
  ON_TRACK: "On track",
  NONE: "Fix in verification",
};
export const SLA_ICON: Partial<Record<SlaStatus, string>> = { BREACHED: "!", DUE_TODAY: "◷", DUE_SOON: "◷" };
