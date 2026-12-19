import React from "react";

/**
 * Switches the page's tab, for a drawer that sends someone to the tab that edits a thing; `repo`
 * picks the Graph tab's repository.
 */
export const OpenTabContext = React.createContext<
  (tab: string, repo?: string) => void
>(() => undefined);

export const useOpenTab = () => React.useContext(OpenTabContext);
