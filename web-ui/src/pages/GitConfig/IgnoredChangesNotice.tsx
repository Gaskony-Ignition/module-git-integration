import React from "react";
import { Button, useToastNotifications } from "../../webui";
import {
  useAckIgnoredChangesMutation,
  useGetIgnoredChangesQuery,
} from "./GitConfig.service";
import { errorToast } from "./errors";
import { useOpenTab } from "./tabs";

// Resources a person changed that Git ignore keeps out of the repository: they are saved on this
// gateway, never committed, never pushed. Ignition records who last changed each resource, so the
// list is people's changes, not the gateway's own writes. Acknowledging hides what is listed until
// one of those resources is changed again.
const IgnoredChangesNotice = () => {
  const { data } = useGetIgnoredChangesQuery(undefined, {
    pollingInterval: 30000,
  });
  const [ack, { isLoading }] = useAckIgnoredChangesMutation();
  const toasts = useToastNotifications();
  const openTab = useOpenTab();
  // The list opens over the page (the tabs under it included), so it closes on its link, on a
  // click anywhere else and on Escape: left open across a tab switch it covered the tabs.
  const ref = React.useRef<HTMLDetailsElement>(null);
  const close = () => {
    if (ref.current) ref.current.open = false;
  };
  React.useEffect(() => {
    const away = (e: MouseEvent) => {
      if (ref.current && !ref.current.contains(e.target as Node)) close();
    };
    const esc = (e: KeyboardEvent) => {
      if (e.key === "Escape") close();
    };
    document.addEventListener("mousedown", away);
    document.addEventListener("keydown", esc);
    return () => {
      document.removeEventListener("mousedown", away);
      document.removeEventListener("keydown", esc);
    };
  }, []);
  if (!data || data.count === 0) {
    return null;
  }
  return (
    <details className="gitcfg-ignored-notice" ref={ref}>
      <summary>
        {data.count} resource{data.count === 1 ? "" : "s"} changed by users{" "}
        {data.count === 1 ? "is" : "are"} ignored by Git ignore and will not
        reach the remote
      </summary>
      {/* Opens over the page, not in it, so the tab under it keeps its room at 1366x640. */}
      <div className="gitcfg-ignored-pop">
        <ul>
          {data.items.map((i) => (
            <li key={i.resource}>
              <span className="gitcfg-mono">{i.resource}</span> · {i.actor} ·{" "}
              {i.time}
            </li>
          ))}
          {data.count > data.items.length ? (
            <li>… and {data.count - data.items.length} more</li>
          ) : null}
        </ul>
        <p className="gitcfg-hint">
          Tick them on under{" "}
          <button
            type="button"
            className="gitcfg-linkbtn"
            onClick={() => {
              close();
              openTab("excluded");
            }}
          >
            Git ignore
          </button>{" "}
          to version them, or dismiss this if they are meant to stay on this
          gateway. It comes back when one of them is changed again.
        </p>
        <Button
          colorClass="secondary"
          disabled={isLoading}
          onClick={() =>
            ack().unwrap().catch(errorToast(toasts, "Could not dismiss"))
          }
        >
          Dismiss
        </Button>
      </div>
    </details>
  );
};

export default IgnoredChangesNotice;
