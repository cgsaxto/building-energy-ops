import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, within } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router";
import { vi } from "vitest";

import type { CaseDetail, CaseView, Verification } from "../api";
import { Case, Cases } from "./Cases";

vi.mock("../auth", () => ({
  currentUser: async () => ({ access_token: "token", expired: false }),
  signIn: vi.fn(),
}));

const aoife = { username: "fm.cork", displayName: "Aoife Demo" };

const cork: CaseView = {
  reference: "EN-2026-0001",
  type: "NON_WORKING_DAY_HIGH_USAGE",
  state: "CLOSED",
  severity: "HIGH",
  building: "CRK-01",
  mprn: null,
  assignee: aoife,
  openedAt: "2026-10-05T05:16:00Z",
  sla: { acknowledgeBy: "2026-10-06", resolveBy: "2026-10-12", status: "NONE" },
  acknowledgedAt: "2026-10-05T08:00:00Z",
  resolution: {
    rootCause: "HVAC_SCHEDULE",
    rootCauseNote: null,
    actionTaken: "Restored the weekend setback",
    resolvedAt: "2026-10-08T13:10:00Z",
  },
  dismissal: null,
  reopenCount: 0,
  extensions: 0,
  unverified: false,
  version: 6,
};

const dublin: CaseView = {
  ...cork,
  reference: "EN-2026-0002",
  type: "DATA_QUALITY",
  state: "INVESTIGATING",
  severity: "MEDIUM",
  building: "DUB-01",
  mprn: "10000000102",
  assignee: { username: "energy.manager", displayName: "Ciarán Demo" },
  sla: { acknowledgeBy: "2026-10-20", resolveBy: "2026-10-23", status: "BREACHED" },
  resolution: null,
};

const day = (date: string, period: "FAULT" | "REPORTING", actual: number, avoided: number | null) => ({
  date,
  period,
  complete: true,
  actualKwh: actual,
  expectedKwh: 60.5,
  excessKwh: actual - 60.5,
  avoidedKwh: avoided,
});

const recovered: Verification = {
  id: "v1",
  status: "COMPLETED",
  reportingFrom: "2026-10-09",
  reportingTo: "2026-10-22",
  extensions: 0,
  completedAt: "2026-10-23T07:00:00Z",
  recoveryOutcome: "RECOVERED",
  savingsStatus: "INDICATIVE",
  savingsReason: null,
  faultDaysUsed: 2,
  faultExcessKwhPerDay: 169.9,
  reportingExcessKwhPerDay: -0.96,
  avoidedKwh: 683.3,
  avoidedCiLowKwh: null,
  avoidedCiHighKwh: null,
  avoidedEur: 170.8,
  avoidedKgCo2: 170.8,
  annualKwh: 19303.1,
  annualEur: 4825.78,
  annualKgCo2: 4825.8,
  cvRmse: 0.08,
  lowConfidence: false,
  weatherAdjusted: false,
  failureReason: null,
  deferralReason: null,
  days: [
    day("2026-10-03", "FAULT", 253.0, null),
    day("2026-10-04", "FAULT", 207.4, null),
    day("2026-10-10", "REPORTING", 60.1, 170.4),
    day("2026-10-11", "REPORTING", 59.6, 170.7),
  ],
};

function detail(overrides: Partial<CaseDetail> = {}): CaseDetail {
  return {
    ...cork,
    occurrences: [
      {
        source: "ANOMALY_CANDIDATE",
        firstDay: "2026-10-03",
        lastDay: "2026-10-04",
        evidenceDays: ["2026-10-03", "2026-10-04"],
        unassessedDays: [],
        excessKwh: 339.7,
        estCostEurPerWeek: 84.93,
        findingType: null,
        detectedAt: "2026-10-05T05:16:00Z",
      },
    ],
    history: [
      { kind: "OPENED", from: null, to: "OPEN", actor: null, details: null, at: "2026-10-05T05:16:00Z" },
      { kind: "RESOLVE", from: "INVESTIGATING", to: "MONITORING", actor: aoife, details: null, at: "2026-10-08T13:10:00Z" },
    ],
    comments: [{ id: "c1", author: aoife, body: "Weekend HVAC schedule restored.", at: "2026-10-08T13:00:00Z" }],
    consumption: [
      { date: "2026-10-02", dayType: "WORKING", plannedActivity: false, actualKwh: 300, complete: true, expectedKwh: null },
      { date: "2026-10-03", dayType: "NON_WORKING", plannedActivity: false, actualKwh: 253, complete: true, expectedKwh: 60 },
    ],
    verifications: [recovered],
    ...overrides,
  };
}

const report = {
  verificationId: "v1",
  generatedAt: "2026-10-23T07:05:00Z",
  sha256: "3f2a9c1d00000000000000000000000000000000000000000000000000000000",
  sizeBytes: 46_100,
  href: "/api/v1/cases/EN-2026-0001/reports/v1",
};

function stub(body: (url: URL) => unknown, reports: unknown[] = []) {
  vi.stubGlobal(
    "fetch",
    vi.fn(async (url: string) => {
      const u = new URL(url, "http://console");
      if (u.pathname.endsWith("/reports")) return Response.json(reports);
      if (u.pathname.includes("/reports/")) {
        return new Response(new Blob(["%PDF-1.7"], { type: "application/pdf" }), {
          headers: { "Content-Disposition": 'attachment; filename="EN-2026-0001-verification-2026-10-23.pdf"' },
        });
      }
      if (u.pathname === "/api/v1/me") return Response.json({ subject: "s", username: "energy.manager", roles: ["ENERGY_MANAGER"] });
      if (u.pathname === "/api/v1/buildings") return Response.json([{ code: "CRK-01", name: "Cork" }, { code: "DUB-01", name: "Dublin" }]);
      const answer = body(u);
      return answer instanceof Response ? answer : Response.json(answer);
    }),
  );
}

function renderAt(path: string) {
  return render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[path]}>
        <Routes>
          <Route path="/cases" element={<Cases />} />
          <Route path="/cases/:reference" element={<Case />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

const caseCalls = () =>
  vi
    .mocked(fetch)
    .mock.calls.map(([url]) => String(url))
    .filter((u) => u.startsWith("/api/v1/cases"));

test("the list shows active cases by default, with the deadline in words and an icon", async () => {
  stub(() => ({ items: [dublin], nextCursor: null }));
  renderAt("/cases");
  const link = await screen.findByRole("link", { name: "EN-2026-0002" });
  expect(caseCalls()[0]).toBe(
    "/api/v1/cases?state=OPEN&state=ASSIGNED&state=INVESTIGATING&state=MONITORING&state=VERIFIED",
  );
  const row = link.closest("tr")!;
  expect(row).toHaveTextContent("Meter data quality · Medium");
  expect(row).toHaveTextContent("Investigating");
  expect(within(row).getByText("Overdue").closest(".sla-breached")).not.toBeNull();
  expect(row).toHaveTextContent("Resolve by 23 Oct 2026");
  expect(row).toHaveTextContent("Ciarán Demo");
});

test("filters go into the request: closed cases, a building, mine", async () => {
  stub(() => ({ items: [], nextCursor: null }));
  renderAt("/cases");
  await screen.findByText("No cases match these filters.");
  fireEvent.click(screen.getByLabelText("Closed or dismissed"));
  fireEvent.change(await screen.findByLabelText("Building"), { target: { value: "CRK-01" } });
  fireEvent.click(screen.getByLabelText("Assigned to me"));
  await vi.waitFor(() =>
    expect(caseCalls().at(-1)).toBe("/api/v1/cases?state=CLOSED&state=DISMISSED&building=CRK-01&mine=true"),
  );
});

test("more cases load from the cursor", async () => {
  stub((u) =>
    u.searchParams.get("cursor") ? { items: [cork], nextCursor: null } : { items: [dublin], nextCursor: "abc" },
  );
  renderAt("/cases?show=all");
  await screen.findByRole("link", { name: "EN-2026-0002" });
  fireEvent.click(screen.getByRole("button", { name: "Show more" }));
  expect(await screen.findByRole("link", { name: "EN-2026-0001" })).toBeInTheDocument();
  expect(caseCalls().at(-1)).toBe("/api/v1/cases?cursor=abc");
  expect(screen.queryByRole("button", { name: "Show more" })).not.toBeInTheDocument();
});

test("a verified case says it recovered and labels the saving indicative, with its fault days", async () => {
  stub(() => detail());
  renderAt("/cases/EN-2026-0001");
  expect(await screen.findByRole("heading", { level: 1 })).toHaveTextContent("EN-2026-0001 High usage on non-working days");
  expect(screen.getByText("HVAC schedule").closest("dd")).toHaveTextContent("Restored the weekend setback");
  expect(screen.getByText("Recovered")).toBeInTheDocument();
  expect(screen.getByText("Indicative saving")).toBeInTheDocument();
  expect(screen.getByText(/Based on 2 fault days: a point estimate/)).toBeInTheDocument();
  expect(screen.getByText("683 kWh")).toBeInTheDocument();
  expect(screen.getByText("19,303 kWh")).toBeInTheDocument();
  expect(screen.queryByText(/90 %/)).not.toBeInTheDocument(); // no interval claimed for an indicative saving
  expect(screen.getByText(/Resolved/).closest("li")).toHaveTextContent("by Aoife Demo");
  expect(screen.getByText("Weekend HVAC schedule restored.")).toBeInTheDocument();
});

test("the before/after chart draws the verification's own days, fault days first", async () => {
  stub(() => detail());
  const { container } = renderAt("/cases/EN-2026-0001");
  const chart = await screen.findByRole("img", { name: /2 fault days and 2 reporting days/ });
  expect(chart.querySelectorAll(".columns path")).toHaveLength(4);
  expect(chart.querySelectorAll(".baseline g")).toHaveLength(4);
  expect(within(chart as unknown as HTMLElement).getByText("Before the fix")).toBeInTheDocument();
  const hit = chart.querySelector("rect.hit")!;
  fireEvent.focus(hit);
  fireEvent.keyDown(hit, { key: "Home" });
  const status = screen.getByRole("status");
  expect(status).toHaveTextContent("3 Oct 2026 · before the fix");
  expect(status).toHaveTextContent("253 kWh");
  expect(status).toHaveTextContent("60.5 kWh");
  const table = container.querySelector("details.table-view table")!;
  expect(within(table as HTMLElement).getAllByRole("row")).toHaveLength(1 + 4);
});

test("an estimated saving shows its 90 % interval", async () => {
  stub(() =>
    detail({
      verifications: [{ ...recovered, savingsStatus: "ESTIMATED", faultDaysUsed: 6, avoidedKwh: 478.6, avoidedCiLowKwh: 459.1, avoidedCiHighKwh: 502.1 }],
    }),
  );
  renderAt("/cases/EN-2026-0001");
  expect(await screen.findByText("Estimated saving")).toBeInTheDocument();
  expect(screen.getByText(/90 %: 459–502 kWh/)).toBeInTheDocument();
});

test("a fault still present: not recovered, and no saving claimed", async () => {
  stub(() =>
    detail({
      state: "INVESTIGATING",
      verifications: [{ ...recovered, recoveryOutcome: "NOT_RECOVERED", savingsStatus: "NOT_ESTIMABLE", savingsReason: "FAULT_NOT_RECOVERED", avoidedKwh: null, annualKwh: null }],
    }),
  );
  renderAt("/cases/EN-2026-0001");
  expect(await screen.findByText("Not recovered")).toBeInTheDocument();
  expect(screen.getByText("Saving not estimable")).toBeInTheDocument();
  expect(screen.getByText(/Fault still present: no saving confirmed yet./)).toBeInTheDocument();
  expect(screen.queryByText(/A year, if the fault had stayed/)).not.toBeInTheDocument();
});

test("without days (a meter or deferred verification) there is no before/after chart, and the reason is shown", async () => {
  stub(() =>
    detail({
      type: "AFTER_HOURS_BASELOAD_CREEP",
      state: "MONITORING",
      verifications: [{ ...recovered, status: "DEFERRED", recoveryOutcome: null, savingsStatus: null, deferralReason: "Check on site.", days: [] }],
    }),
  );
  renderAt("/cases/EN-2026-0001");
  expect(await screen.findByText("Verification deferred")).toBeInTheDocument();
  expect(screen.getByText("Check on site.")).toBeInTheDocument();
  expect(screen.queryByRole("img", { name: /before and after/ })).not.toBeInTheDocument();
  expect(screen.getByRole("img", { name: /by day/ })).toBeInTheDocument(); // the context chart stays
});

test("a case the caller may not see shows core-api's answer", async () => {
  stub(() => Response.json({ detail: "No case EN-2026-0009" }, { status: 404 }));
  renderAt("/cases/EN-2026-0009");
  expect(await screen.findByRole("alert")).toHaveTextContent("No case EN-2026-0009");
});

test("the verification report downloads with the staff token, under core-api's filename", async () => {
  stub(() => detail(), [report]);
  const createObjectURL = vi.fn(() => "blob:report");
  vi.stubGlobal("URL", Object.assign(URL, { createObjectURL, revokeObjectURL: vi.fn() }));
  const clicked: string[] = [];
  vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (this: HTMLAnchorElement) {
    clicked.push(this.download);
  });
  renderAt("/cases/EN-2026-0001");

  const button = await screen.findByRole("button", { name: "Download the PDF: 9 Oct 2026 to 22 Oct 2026" });
  const line = button.closest("li")!;
  expect(line).toHaveTextContent("Recovered · made 23 Oct 2026");
  expect(line).toHaveTextContent("45 KB");
  expect(within(line).getByText(/SHA-256 3f2a9c1d0000…/)).toHaveAttribute("title", report.sha256);

  fireEvent.click(button);
  await vi.waitFor(() => expect(clicked).toEqual(["EN-2026-0001-verification-2026-10-23.pdf"]));
  expect(fetch).toHaveBeenCalledWith(report.href, { headers: { Authorization: "Bearer token" } });
  expect(createObjectURL).toHaveBeenCalled();
});

test("a verification analysed moments ago says its report is being prepared", async () => {
  stub(() => detail(), []);
  renderAt("/cases/EN-2026-0001");
  expect(await screen.findByText("The verification report is being prepared.")).toBeInTheDocument();
});

test("a deferred verification has no report and says nothing about one", async () => {
  stub(
    () =>
      detail({
        verifications: [{ ...recovered, status: "DEFERRED", recoveryOutcome: null, savingsStatus: null, deferralReason: "Check on site.", days: [] }],
      }),
    [],
  );
  renderAt("/cases/EN-2026-0001");
  await screen.findByText("Verification deferred");
  expect(screen.queryByText(/report/i)).not.toBeInTheDocument();
});
