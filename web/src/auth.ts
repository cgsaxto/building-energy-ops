import { UserManager, WebStorageStateStore, type User } from "oidc-client-ts";

/**
 * Staff sign in with Keycloak (NFR-01, ADR-0007): authorization code with PKCE, the public client
 * `energyops-console`. Tokens live in session storage, so closing the tab signs out of the console.
 */
export const userManager = new UserManager({
  authority: import.meta.env.VITE_OIDC_AUTHORITY ?? "http://localhost:8180/realms/energyops",
  client_id: "energyops-console",
  redirect_uri: `${window.location.origin}/callback`,
  post_logout_redirect_uri: `${window.location.origin}/`,
  response_type: "code",
  scope: "openid",
  automaticSilentRenew: true,
  userStore: new WebStorageStateStore({ store: window.sessionStorage }),
});

/** Where to come back to after signing in. */
export function signIn(returnTo: string = window.location.pathname + window.location.search): Promise<void> {
  return userManager.signinRedirect({ state: { returnTo } });
}

export async function currentUser(): Promise<User | null> {
  const user = await userManager.getUser();
  return user && !user.expired ? user : null;
}
