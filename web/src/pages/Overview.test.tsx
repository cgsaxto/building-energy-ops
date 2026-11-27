import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { vi } from "vitest";

import type { BuildingOverview, Overview as OverviewData } from "../api";
import { headline, Overview } from "./Overview";

vi.mock("../auth", () => ({
  currentUser: async () => ({ access_token: "token", expired: false }),
  signIn: vi.fn(),
}));

const none = { cases: 0, annualKwh: 0, annualEur: 0, annualKgCo2: 0 };

function building(code: string, name: string, overrides: Partial<BuildingOverview> = {}): BuildingOverview {
  return {
    code,
    name,
    consumption: {
      actualKwh: 41_250,
      daysWithReadings: 30,
      completeDays: 30,
      comparedDays: 30,
      actualKwhCompared: 41_250,
      expectedKwhCompared: 37_500,
    },
    openCases: { total: 0, bySla: {}, bySeverity: {} },
    verifiedCases: 0,
    savings: { estimated: none, indicative: none },
    ...overrides,
  };
}

const dublin = building("DUB-01", "Brightwater Dublin office", {
  openCases: { total: 2, bySla: { BREACHED: 1, ON_TRACK: 1 }, bySeverity: { HIGH: 1, MEDIUM: 1 } },
  verifiedCases: 1,
  savings: { estimated: { cases: 1, annualKwh: 19_262.4, annualEur: 4_623, annualKgCo2: 6_550 }, indicative: none },
});
const cork = building("CRK-01", "Brightwater Cork office", {
  consumption: {
    actualKwh: 0,
    daysWithReadings: 0,
    completeDays: 0,
    comparedDays: 0,
    actualKwhCompared: 0,
    expectedKwhCompared: 0,
  },
});

function overview(buildings: BuildingOverview[], totals: Partial<BuildingOverview> = {}): OverviewData {
  return {
    from: "2026-09-24",
    to: "2026-10-23",
    totals: { ...dublin, code: "ALL", name: "All buildings", ...totals },
    buildings,
  };
}

function renderOverview(body: unknown, path = "/", status = 200) {
  vi.stubGlobal(
    "fetch",
    // Like core-api, the answer carries the period asked for.
    vi.fn(async (url: string) => {
      const asked = Object.fromEntries(new URL(url, "http://console").searchParams);
      return Response.json(status === 200 ? { ...(body as object), ...asked } : body, { status });
    }),
  );
  return render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[path]}>
        <Overview />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

test("the headline is a sentence: what needs attention, then what verified fixes save", () => {
  expect(headline(dublin)).toBe(
    "Two cases need attention, 1 past its deadline. Verified fixes save an estimated 19,300 kWh a year.",
  );
  expect(headline(building("X", "x"))).toBe("No cases need attention. No fix has been verified yet.");
  expect(
    headline(
      building("X", "x", {
        openCases: { total: 1, bySla: { ON_TRACK: 1 }, bySeverity: {} },
        verifiedCases: 2,
        savings: {
          estimated: { cases: 1, annualKwh: 640, annualEur: 150, annualKgCo2: 200 },
          indicative: { cases: 1, annualKwh: 12_480, annualEur: 3_000, annualKgCo2: 4_200 },
        },
      }),
    ),
  ).toBe("One case needs attention. Verified fixes save an estimated 640 kWh a year, and an indicative 12,500 kWh more.");
});

test("one row per building, with SLA status in words and the two kinds of saving kept apart", async () => {
  renderOverview(overview([dublin, cork]));
  const table = await screen.findByRole("table");
  const [, dub, crk] = within(table).getAllByRole("row");

  expect(within(dub).getByRole("rowheader")).toHaveTextContent("DUB-01Brightwater Dublin office");
  expect(dub).toHaveTextContent("41,250 kWh");
  expect(dub).toHaveTextContent("+10 %");
  expect(within(dub).getByText("30 days")).toBeInTheDocument();
  expect(within(dub).getByText("1 overdue")).toHaveClass("sla-breached");
  expect(within(dub).getByText("1 on track")).toBeInTheDocument();
  const cells = within(dub).getAllByRole("cell");
  expect(cells[4]).toHaveTextContent("19,262 kWh€4,623");
  expect(cells[5]).toHaveTextContent("—");

  expect(crk).toHaveTextContent("No readings");
  expect(crk).toHaveTextContent("No expectation yet");
  expect(crk).toHaveTextContent("None");
});

test("the period comes from the address and changing it asks for that period", async () => {
  renderOverview(overview([dublin]), "/?from=2026-10-01&to=2026-10-14");
  await screen.findByRole("table");
  expect(fetch).toHaveBeenCalledWith("/api/v1/overview?from=2026-10-01&to=2026-10-14", expect.anything());

  fireEvent.change(screen.getByLabelText("From"), { target: { value: "2026-10-05" } });
  await vi.waitFor(() =>
    expect(fetch).toHaveBeenCalledWith("/api/v1/overview?from=2026-10-05&to=2026-10-14", expect.anything()),
  );
  fireEvent.click(screen.getByRole("button", { name: "Show the latest 30 days" }));
  await vi.waitFor(() => expect(fetch).toHaveBeenLastCalledWith("/api/v1/overview", expect.anything()));
});

test("without a period the latest 30 days are shown, and nothing offers to reset", async () => {
  renderOverview(overview([dublin]));
  await screen.findByRole("table");
  expect(fetch).toHaveBeenCalledWith("/api/v1/overview", expect.anything());
  expect(screen.getByText(/Consumption from 24 Sept 2026 to 23 Oct 2026/)).toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "Show the latest 30 days" })).not.toBeInTheDocument();

  // Moving one end keeps the other where it was shown, instead of letting core-api default it.
  fireEvent.change(screen.getByLabelText("To"), { target: { value: "2026-10-16" } });
  await vi.waitFor(() =>
    expect(fetch).toHaveBeenLastCalledWith("/api/v1/overview?from=2026-09-24&to=2026-10-16", expect.anything()),
  );
});

test("a facility manager without buildings is told why the overview is empty", async () => {
  renderOverview(overview([], { openCases: { total: 0, bySla: {}, bySeverity: {} }, savings: { estimated: none, indicative: none } }));
  expect(await screen.findByText(/No buildings are assigned to you yet/)).toBeInTheDocument();
});

test("a failed request shows core-api's problem detail", async () => {
  renderOverview({ detail: "from must not be after to" }, "/?from=2026-10-10&to=2026-10-01", 400);
  expect(await screen.findByRole("alert")).toHaveTextContent("from must not be after to");
});
