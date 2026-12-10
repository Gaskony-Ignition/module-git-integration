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
  if (!data || data.count === 0) {
    return null;
  }
  return (
    <details className="gitcfg-ignored-notice">
      <summary>
        {data.count} resource{data.count === 1 ? "" : "s"} changed by users{" "}
        {data.count === 1 ? "is" : "are"} ignored by Git ignore and will not
        reach the remote
      </summary>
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
          onClick={() => openTab("excluded")}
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
    </details>
  );
};

export default IgnoredChangesNotice;
