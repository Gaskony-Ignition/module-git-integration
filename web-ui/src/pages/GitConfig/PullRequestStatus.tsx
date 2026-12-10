import React from "react";
import { Button, useToastNotifications } from "../../webui";
import { SelectInput, TextInput } from "./fields";
import {
  useGetBranchPrsQuery,
  useGetCredentialsQuery,
  useSaveBranchPrsSettingsMutation,
} from "./GitConfig.service";
import { errorToast } from "./errors";
import { selectValue } from "./selectValue";

// Where the Branches tab reads pull request state from. A connection setting like the rest of this
// tab, so it sits with the credentials: the API address, and the token that may read pull requests
// (the remote's own HTTPS credential when it has one, else a separate one). Optional: with nothing
// set the Branches tab simply shows no pull request state, and Fetch, Pull and Push never use it.
const PullRequestStatus = () => {
  const { data: prs } = useGetBranchPrsQuery();
  const { data: creds } = useGetCredentialsQuery();
  const [save, { isLoading: saving }] = useSaveBranchPrsSettingsMutation();
  const toasts = useToastNotifications();
  const [apiBase, setApiBase] = React.useState("");
  const [credentialId, setCredentialId] = React.useState("0");
  const loaded = React.useRef(false);
  React.useEffect(() => {
    if (prs && !loaded.current) {
      loaded.current = true;
      setApiBase(prs.apiBase ?? "");
      setCredentialId(String(prs.credentialId ?? 0));
    }
  }, [prs]);

  return (
    <details className="gitcfg-prs-details">
      <summary>
        Pull request status (optional):{" "}
        {prs?.error ? prs.error : prs ? `read from ${prs.repo}.` : "…"}
      </summary>
      <div className="gitcfg-branch-tool-row gitcfg-prs-form">
        <SelectInput
          label="Provider"
          value="github"
          values={[{ label: "GitHub / GitHub Enterprise", value: "github" }]}
          onChange={() => undefined}
        />
        <TextInput
          label="API base URL (blank: github.com; Enterprise: https://host/api/v3)"
          value={apiBase}
          onChange={(e: React.ChangeEvent<HTMLInputElement>) =>
            setApiBase(e.target.value)
          }
        />
        <SelectInput
          label="Token"
          value={credentialId}
          values={[
            { label: "The remote's own HTTPS credential", value: "0" },
            ...(creds?.credentials ?? [])
              .filter((c) => c.type === "HTTPS")
              .map((c) => ({
                label: `${c.label}${c.host ? ` (${c.host})` : ""}`,
                value: String(c.id),
              })),
          ]}
          onChange={(e: unknown) => setCredentialId(selectValue(e))}
        />
        <Button
          colorClass="primary"
          disabled={saving}
          onClick={() =>
            save({
              provider: "github",
              apiBase,
              credentialId: Number(credentialId),
            })
              .unwrap()
              .then(() => toasts.notifySuccess("Saved"))
              .catch(errorToast(toasts, "Could not save"))
          }
        >
          Save
        </Button>
      </div>
      <p className="gitcfg-hint">
        Shows each branch&apos;s pull request (open, merged or closed) on the
        Branches tab. Fetch, Pull and Push never use it. Over SSH, add an HTTPS
        credential here for this (host github.com, or your server), then pick it
        as the token. Least privilege: a fine-grained token limited to the one
        repository, read-only for Pull requests and for Commit statuses and
        Checks. If the organisation uses SAML SSO, authorise the token for it.
      </p>
    </details>
  );
};

export default PullRequestStatus;
