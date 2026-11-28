import { useQuery } from "@tanstack/react-query";
import { useEffect, useState } from "react";
import { NavLink, Route, Routes, useNavigate } from "react-router";

import { getJson, type Me } from "./api";
import { currentUser, signIn, userManager } from "./auth";
import { Building, Buildings } from "./pages/Buildings";
import { Case, Cases } from "./pages/Cases";
import { Overview } from "./pages/Overview";
import { Placeholder } from "./pages/Placeholder";

/** Signs in before anything else renders; then the console's layout and pages. */
export function App() {
  const [ready, setReady] = useState(false);
  const navigate = useNavigate();

  useEffect(() => {
    let cancelled = false;
    (async () => {
      if (window.location.pathname === "/callback") {
        const user = await userManager.signinRedirectCallback();
        const returnTo = (user.state as { returnTo?: string } | undefined)?.returnTo ?? "/";
        if (!cancelled) {
          navigate(returnTo === "/callback" ? "/" : returnTo, { replace: true });
          setReady(true);
        }
        return;
      }
      if (await currentUser()) {
        if (!cancelled) setReady(true);
      } else {
        await signIn();
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [navigate]);

  if (!ready) {
    return <p className="signing-in">Signing in…</p>;
  }
  return <Shell />;
}

const ROLE_NAMES: Record<string, string> = {
  ENERGY_MANAGER: "Energy manager",
  FACILITY_MANAGER: "Facility manager",
  VIEWER: "Viewer",
};

export function Shell() {
  const me = useQuery({ queryKey: ["me"], queryFn: () => getJson<Me>("/api/v1/me") });
  const role = me.data?.roles.map((r) => ROLE_NAMES[r]).find(Boolean);

  return (
    <div className="shell">
      <header className="masthead">
        <a className="brand" href="/">
          Building Energy Ops
        </a>
        <nav aria-label="Main">
          <NavLink to="/" end>
            Overview
          </NavLink>
          <NavLink to="/buildings">Buildings</NavLink>
          <NavLink to="/cases">Cases</NavLink>
        </nav>
        <div className="who">
          {me.data && (
            <span>
              {me.data.username}
              {role && <span className="role">{role}</span>}
            </span>
          )}
          <button type="button" className="quiet" onClick={() => userManager.signoutRedirect()}>
            Sign out
          </button>
        </div>
      </header>
      <main>
        <Routes>
          <Route path="/" element={<Overview />} />
          <Route path="/buildings" element={<Buildings />} />
          <Route path="/buildings/:code" element={<Building />} />
          <Route path="/cases" element={<Cases />} />
          <Route path="/cases/:reference" element={<Case />} />
          <Route path="*" element={<Placeholder title="Page not found" />} />
        </Routes>
      </main>
    </div>
  );
}
