import React from "react";

/**
 * Closes a pop-up that opens over the page (the set-up steps, the Conflicts state's detail) on a
 * click outside `ref` or on Escape, so it never stays over the controls under it.
 */
export const useDismiss = (
  ref: React.RefObject<HTMLElement>,
  open: boolean,
  onClose: () => void,
) => {
  React.useEffect(() => {
    if (!open) return undefined;
    const away = (e: MouseEvent) => {
      if (ref.current && !ref.current.contains(e.target as Node)) onClose();
    };
    const esc = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    document.addEventListener("mousedown", away);
    document.addEventListener("keydown", esc);
    return () => {
      document.removeEventListener("mousedown", away);
      document.removeEventListener("keydown", esc);
    };
  }, [ref, open, onClose]);
};
