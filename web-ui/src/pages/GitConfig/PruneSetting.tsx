import React from "react";
import { useToastNotifications } from "../../webui";
import {
  useGetRemoteQuery,
  useSetBranchPruneMutation,
} from "./GitConfig.service";
import { errorToast } from "./errors";

// Delete merged branches on Fetch: this gateway's own setting, not part of the policy record, so
// it saves the moment it is ticked (it sat in the page header until 4.12.0).
const PruneSetting = () => {
  const { data: remote } = useGetRemoteQuery();
  const [setPrune] = useSetBranchPruneMutation();
  const toasts = useToastNotifications();
  return (
    <tr>
      <td colSpan={2}>
        <label
          className="gitcfg-check"
          title="After Fetch, deletes a local branch that is merged into the remote's default branch and no longer exists on the remote. A branch with unmerged commits is never deleted. Saved at once."
        >
          <input
            type="checkbox"
            checked={remote?.pruneMergedOnFetch !== false}
            onChange={(e) =>
              setPrune({ on: e.target.checked })
                .unwrap()
                .catch(errorToast(toasts, "Could not save"))
            }
          />
          Delete merged branches
        </label>
      </td>
    </tr>
  );
};

export default PruneSetting;
