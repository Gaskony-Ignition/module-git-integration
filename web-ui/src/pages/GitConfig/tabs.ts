import React from "react";

/**
 * Switches the page's tab, for a drawer that sends someone to the tab that edits a thing; `repo`
 * picks the repository Changes and History show.
 */
export const OpenTabContext = React.createContext<
  (tab: string, repo?: string) => void
>(() => undefined);

export const useOpenTab = () => React.useContext(OpenTabContext);

// The gateway's own repository, as Changes and History name it (a project's is its name).
export const CONFIG_REPO = "*config";
