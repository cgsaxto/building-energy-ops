import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, within } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router";
import { vi } from "vitest";

import type { ConsumptionPoint } from "../api";
import { Building, Buildings } from "./Buildings";

vi.mock("../auth", () => ({
  currentUser: async () => ({ access_token: "token", expired: false }),
  signIn: vi.fn(),
}));

const cork = {
  code: "CRK-01",
  name: "Cork, Lapps Quay",
  eircode: null,
  floorAreaM2: 800,
  latitude: 51.898,
  longitude: -8.465,
  stationId: "cork-airport",
  openingTime: "08:00:00",
  closingTime: "18:00:00",
  meters: [{ mprn: "10000000201", serialNumber: "SIM-CRK-1" }],
  facilityManagers: ["fm.cork"],
};

/** Fri 2 Oct to Sun 4 Oct 2026 by hour: Saturday high, a planned activity on Sunday morning. */
function hours(): ConsumptionPoint[] {
  return ["2026-10-02", "2026-10-03", "2026-10-04"].flatMap((date, d) =>
    Array.from({ length: 24 }, (_, h) => ({
      start: `${date}T${String(h).padStart(2, "0")}:00:00Z`,
      localDate: date,
      localHour: h,
      dayType: d === 0 ? ("WORKING" as const) : ("NON_WORKING" as const),
      plannedActivity: d === 2 && h >= 8 && h < 12,
      actualKwh: d === 1 ? 9.5 : 2.1,
      complete: true,
      expectedKwh: d === 0 ? null : 2.0,
      lowerKwh: d === 0 ? null : 1.0,
      upperKwh: d === 0 ? null : 3.0,
      lowConfidence: false,
    })),
  );
}

function days(): ConsumptionPoint[] {
  return hours()
    .filter((p) => p.localHour === 0)
    .map((p) => ({ ...p, localHour: null, plannedActivity: false, actualKwh: (p.actualKwh ?? 0) * 24, lowerKwh: null, upperKwh: null, expectedKwh: p.expectedKwh && 48 }));
}

function stub(roles: string[]) {
  vi.stubGlobal(
    "fetch",
    vi.fn(async (url: string) => {
      const u = new URL(url, "http://console");
      if (u.pathname === "/api/v1/me") return Response.json({ subject: "s", username: "u", roles });
      if (u.pathname === "/api/v1/buildings") return Response.json([cork]);
      if (u.pathname === "/api/v1/buildings/CRK-01") return Response.json(cork);
      if (u.pathname === "/api/v1/buildings/CRK-01/consumption") {
        const by = u.searchParams.get("granularity");
        return Response.json({
          building: "CRK-01",
          from: u.searchParams.get("from") ?? "2026-10-02",
          to: u.searchParams.get("to") ?? "2026-10-04",
          granularity: by,
          timezone: "Europe/Dublin",
          meters: 1,
          points: by === "hour" ? hours() : days(),
        });
      }
      return Response.json({ detail: "No building with code X" }, { status: 404 });
    }),
  );
}

function renderAt(path: string) {
  return render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[path]}>
        <Routes>
          <Route path="/buildings" element={<Buildings />} />
          <Route path="/buildings/:code" element={<Building />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

const calls = () => vi.mocked(fetch).mock.calls.map(([url]) => String(url));

test("the building list links each building to its page", async () => {
  stub(["ENERGY_MANAGER"]);
  renderAt("/buildings");
  const link = await screen.findByRole("link", { name: "CRK-01" });
  expect(link).toHaveAttribute("href", "/buildings/CRK-01");
  const row = link.closest("tr")!;
  expect(row).toHaveTextContent("08:00 to 18:00");
  expect(row).toHaveTextContent("800 m²");
  expect(row).toHaveTextContent("fm.cork");
});

test("a manager sees hours by default: two series, shaded non-working days, a planned activity strip", async () => {
  stub(["FACILITY_MANAGER"]);
  const { container } = renderAt("/buildings/CRK-01");
  expect(await screen.findByRole("img", { name: /by hour, 2 Oct 2026 to 4 Oct 2026/ })).toBeInTheDocument();
  expect(calls()).toContain("/api/v1/buildings/CRK-01/consumption?granularity=hour");
  expect(screen.getByRole("heading", { level: 2 })).toHaveTextContent("329 kWh from 2 Oct 2026 to 4 Oct 2026");

  expect(container.querySelector("path.series.actual")).not.toBeNull();
  expect(container.querySelector("path.series.expected")).not.toBeNull();
  expect(container.querySelector("path.band")).not.toBeNull();
  expect(container.querySelectorAll(".shade rect")).toHaveLength(1); // Saturday and Sunday, one run
  expect(container.querySelectorAll(".activity rect")).toHaveLength(1);
  const legend = within(screen.getByRole("list", { name: "Legend" }));
  for (const item of ["Actual", "Expected", "95 % band", "Non-working day", "Planned activity"]) {
    expect(legend.getByText(item)).toBeInTheDocument();
  }
});

test("the readout follows the arrow keys and lists both series", async () => {
  stub(["ENERGY_MANAGER"]);
  renderAt("/buildings/CRK-01");
  const readout = await screen.findByRole("img");
  const hit = readout.querySelector("rect.hit")!;
  fireEvent.focus(hit);
  expect(screen.getByRole("status")).toHaveTextContent("Sun 4 Oct, 23:00");
  fireEvent.keyDown(hit, { key: "Home" });
  const status = screen.getByRole("status");
  expect(status).toHaveTextContent("Fri 2 Oct, 00:00");
  expect(status).toHaveTextContent("2.1 kWh");
  expect(status).toHaveTextContent("Not judged");
  fireEvent.keyDown(hit, { key: "ArrowRight" });
  expect(screen.getByRole("status")).toHaveTextContent("Fri 2 Oct, 01:00");
  fireEvent.blur(hit);
  expect(screen.queryByRole("status")).not.toBeInTheDocument();
});

test("the table view carries every value without hovering", async () => {
  stub(["ENERGY_MANAGER"]);
  renderAt("/buildings/CRK-01");
  await screen.findByRole("img");
  const table = screen.getByRole("table");
  expect(within(table).getAllByRole("row")).toHaveLength(1 + 72);
  const saturdayNoon = within(table).getByRole("rowheader", { name: "Sat 3 Oct, 12:00" }).closest("tr")!;
  expect(saturdayNoon).toHaveTextContent("9.5 kWh");
  expect(saturdayNoon).toHaveTextContent("1.0–3.0 kWh");
  expect(saturdayNoon).toHaveTextContent("Non-working day");
});

test("switching to days asks for the default daily period", async () => {
  stub(["ENERGY_MANAGER"]);
  renderAt("/buildings/CRK-01?from=2026-10-01&to=2026-10-04");
  await screen.findByRole("img");
  fireEvent.click(screen.getByLabelText("By day"));
  await screen.findByRole("img", { name: /by day/ });
  expect(calls()).toContain("/api/v1/buildings/CRK-01/consumption?granularity=day");
  expect(screen.queryByRole("cell", { name: /band/ })).not.toBeInTheDocument();
  // The legend lists only what this period contains: days carry no band and these none of the activity.
  const legend = within(screen.getByRole("list", { name: "Legend" }));
  expect(legend.queryByText("95 % band")).not.toBeInTheDocument();
  expect(legend.queryByText("Planned activity")).not.toBeInTheDocument();
});

test("a viewer gets days only, and is told why", async () => {
  stub(["VIEWER"]);
  renderAt("/buildings/CRK-01?by=hour");
  await screen.findByRole("img", { name: /by day/ });
  expect(screen.queryByLabelText("By hour")).not.toBeInTheDocument();
  expect(screen.getByText(/Hourly data is for energy and facility managers/)).toBeInTheDocument();
  expect(calls().some((u) => u.includes("granularity=hour"))).toBe(false);
});

test("an unknown building shows core-api's answer", async () => {
  stub(["ENERGY_MANAGER"]);
  renderAt("/buildings/XXX-01");
  expect(await screen.findByRole("alert")).toHaveTextContent("No building with code X");
});
