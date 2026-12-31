import { useToastNotifications } from "../../webui";

// A browser gives a page no navigator.clipboard on plain HTTP (except on localhost), which is how
// many gateways are opened. The older copy command still works there, from a click.
const legacyCopy = (text: string): boolean => {
  const was = document.activeElement as HTMLElement | null;
  const box = document.createElement("textarea");
  box.value = text;
  box.readOnly = true;
  box.style.position = "fixed";
  box.style.opacity = "0";
  // Beside the pressed button: a dialog takes focus back from anything outside it.
  (was?.parentElement ?? document.body).appendChild(box);
  try {
    box.select();
    return document.execCommand("copy");
  } catch {
    return false;
  } finally {
    box.remove();
    was?.focus({ preventScroll: true });
  }
};

type Toasts = ReturnType<typeof useToastNotifications>;

const copied = async (text: string): Promise<boolean> => {
  if (!navigator.clipboard) return legacyCopy(text);
  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch {
    return false;
  }
};

/** Copies text and says so, or says that it could not: never neither. */
export const copyText = async (toasts: Toasts, text: string, done: string) => {
  if (await copied(text)) toasts.notifySuccess(done);
  else toasts.notifyError("Could not copy — select the text instead");
};
