import {
  BaseQueryFn,
  createApi,
  FetchArgs,
  fetchBaseQuery,
  FetchBaseQueryError,
} from "@reduxjs/toolkit/query/react";
import { BASE } from "../config";

// The gateway's web-session access control requires an X-CSRF-Token header on unsafe (mutating)
// requests. GET is exempt, so we lazily fetch the current session's token from /csrf and cache it,
// then attach it on mutations.
let csrfToken: string | null = null;

// A /csrf request already out, shared: two refusals together ask for the token once.
let csrfAsking: Promise<string | null> | null = null;

function getCsrfToken(): Promise<string | null> {
  if (csrfToken) {
    return Promise.resolve(csrfToken);
  }
  if (!csrfAsking) {
    csrfAsking = askCsrfToken().finally(() => {
      csrfAsking = null;
    });
  }
  return csrfAsking;
}

async function askCsrfToken(): Promise<string | null> {
  try {
    const res = await fetch(`${BASE}/csrf`, {
      headers: { Accept: "application/json" },
      credentials: "same-origin",
      // Asked for from prepareHeaders, which the request's own timeout cannot interrupt: one that
      // never answered would keep the operation counted as running for good.
      signal: AbortSignal.timeout(60_000),
    });
    if (res.ok) {
      const json = await res.json();
      csrfToken = json && json.token ? json.token : null;
    }
  } catch {
    // leave token null; the mutation will surface any auth error
  }
  return csrfToken;
}

const fetchQuery = fetchBaseQuery({
  baseUrl: "",
  // A request that never answers would otherwise keep its operation running for good (and the
  // commit panel's check for ticked files that left the list off). The gateway gives up on a
  // remote silent for 60 s but not on a long transfer that keeps moving, so this is set well past
  // any fetch, pull or push a page would sit through: 30 minutes. It only stops the page waiting:
  // the gateway carries the operation on, and the page shows a timeout error and counts it ended.
  timeout: 1_800_000,
  prepareHeaders: async (headers, { type, endpoint }) => {
    headers.set("Accept", "application/json");
    // getSecretProviders is a query sent as POST (its route needs WRITE).
    if (type === "mutation" || endpoint === "getSecretProviders") {
      const token = await getCsrfToken();
      if (token) {
        headers.set("X-CSRF-Token", token);
      }
    }
    return headers;
  },
});

// The cached token goes stale when the session is renewed without a reload, and every operation
// was then refused until one. A refusal (401 or 403) asks for the current token and sends once
// more, only when it differs from the one sent: a refusal for another reason (a permission, the
// Git policy) keeps its token and is not sent twice.
const fetchWithToken: typeof fetchQuery = async (args, api, extra) => {
  const r = await fetchQuery(args, api, extra);
  const status = r.error?.status;
  if (status !== 401 && status !== 403) {
    return r;
  }
  // The token this request carried, not the cache: another request's retry may already have
  // replaced the cache while this one was out, and that newer token is kept and used.
  const sent = r.meta?.request.headers.get("X-CSRF-Token") ?? null;
  if (csrfToken === sent) {
    csrfToken = null;
  }
  const fresh = await getCsrfToken();
  return fresh && fresh !== sent ? fetchQuery(args, api, extra) : r;
};

// This browser tab's own operations (every mutation but the hold's renewal): how many are
// running, and when the last one's reply came, taken before RTK dispatches it, so before the
// refetch it sets off starts.
let opsRunning = 0;
let opsSettledAt = 0;
export const pageOps = () => ({ running: opsRunning, settledAt: opsSettledAt });

const baseQuery: BaseQueryFn<
  string | FetchArgs,
  unknown,
  FetchBaseQueryError
> = async (args, api, extra) => {
  if (api.endpoint === "getUncommitted") {
    // The uncommitted list carries when it was asked for (askedAt): the query's own
    // startedTimeStamp can already be the next request's when the list is drawn, as a refetch held
    // back behind it starts in the same render.
    const askedAt = Date.now();
    const r = await fetchQuery(args, api, extra);
    return r.data && typeof r.data === "object"
      ? { ...r, data: { ...r.data, askedAt } }
      : r;
  }
  const send =
    api.type === "mutation" || api.endpoint === "getSecretProviders"
      ? fetchWithToken
      : fetchQuery;
  if (api.type !== "mutation" || api.endpoint === "commitHold") {
    return send(args, api, extra);
  }
  opsRunning += 1;
  try {
    return await send(args, api, extra);
  } finally {
    opsRunning -= 1;
    opsSettledAt = Date.now();
  }
};

const baseApi = createApi({
  reducerPath: "gitConfigApi",
  baseQuery,
  tagTypes: [
    "definition",
    "audit",
    "status",
    "history",
    "remote",
    "credentials",
    "secretProviders",
    "tree",
    "ignore",
    "projects",
    "events",
    "branches",
    "prs",
    "uncommitted",
    "conflicts",
    "practice",
  ],
  endpoints: () => ({}),
  keepUnusedDataFor: 0,
});

export default baseApi;
