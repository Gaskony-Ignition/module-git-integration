import React from "react";

// The height left in the page's scrolling area (the gateway shell's main section) once everything
// above this element (the tools row, a refusal) and below it (the page's padding) is laid out, so
// that area never scrolls; the panes scroll inside.
export const useFillHeight = (ref: React.RefObject<HTMLElement>) => {
  const [h, setH] = React.useState<number>(0);
  React.useLayoutEffect(() => {
    const measure = () => {
      const el = ref.current;
      if (!el) return;
      let box: HTMLElement | null = el.parentElement;
      while (box && !/(auto|scroll)/.test(getComputedStyle(box).overflowY)) {
        box = box.parentElement;
      }
      const r = el.getBoundingClientRect();
      if (!box) {
        setH(Math.max(160, Math.floor(window.innerHeight - r.top - 24)));
        return;
      }
      const b = box.getBoundingClientRect();
      const top = r.top - b.top + box.scrollTop;
      // The gateway's shell stretches its outlet to the main section's height, so the box's
      // scrollHeight counts empty space as if it were below this element, and the first height
      // measured would stay. Below is what the page lays out under it, the padding round it down
      // to the box, and what the shell puts after it in a column (the trial banner).
      let page: HTMLElement | null = null;
      for (
        let e: HTMLElement | null = el;
        e && e !== box;
        e = e.parentElement
      ) {
        if (e.classList.contains("gitcfg")) page = e;
      }
      let below = box.scrollHeight - (top + r.height);
      if (page) {
        below =
          page.getBoundingClientRect().bottom -
          r.bottom +
          parseFloat(getComputedStyle(page).marginBottom);
        for (
          let e: HTMLElement | null = page;
          e && e !== box;
          e = e.parentElement
        ) {
          const parent = e.parentElement;
          if (!parent) break;
          const pcs = getComputedStyle(parent);
          below +=
            parseFloat(pcs.paddingBottom) + parseFloat(pcs.borderBottomWidth);
          if (/flex/.test(pcs.display) && pcs.flexDirection.startsWith("row")) {
            continue;
          }
          for (let s = e.nextElementSibling; s; s = s.nextElementSibling) {
            const cs = getComputedStyle(s);
            if (cs.position === "absolute" || cs.position === "fixed") continue;
            below +=
              s.getBoundingClientRect().height +
              parseFloat(cs.marginTop) +
              parseFloat(cs.marginBottom);
          }
        }
      }
      setH(Math.max(160, Math.floor(box.clientHeight - top - below)));
    };
    measure();
    window.addEventListener("resize", measure);
    return () => window.removeEventListener("resize", measure);
  });
  return h;
};
