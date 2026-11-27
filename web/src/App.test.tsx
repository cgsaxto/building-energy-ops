import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { vi } from "vitest";

import { Shell } from "./App";

vi.mock("./auth", () => ({
  currentUser: async () => ({ access_token: "token", expired: false }),
  signIn: vi.fn(),
  userManager: { signoutRedirect: vi.fn() },
}));

function renderShell(path = "/") {
  vi.stubGlobal(
    "fetch",
    vi.fn(async (url: string) =>
      url === "/api/v1/me"
        ? Response.json({ subject: "s", username: "fm.cork", roles: ["FACILITY_MANAGER"] })
        : Response.json({ detail: "Not in this test" }, { status: 404 }),
    ),
  );
  return render(
    <QueryClientProvider client={new QueryClient()}>
      <MemoryRouter initialEntries={[path]}>
        <Shell />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

test("the shell shows who is signed in, with their role, and the navigation", async () => {
  renderShell();
  expect(await screen.findByText("fm.cork")).toBeInTheDocument();
  expect(screen.getByText("Facility manager")).toBeInTheDocument();
  expect(screen.getByRole("link", { name: "Overview" })).toHaveClass("active");
  expect(screen.getByRole("button", { name: "Sign out" })).toBeInTheDocument();
});

test("the API is called with the staff token", async () => {
  renderShell();
  await screen.findByText("fm.cork");
  expect(fetch).toHaveBeenCalledWith("/api/v1/me", { headers: { Authorization: "Bearer token" } });
});
