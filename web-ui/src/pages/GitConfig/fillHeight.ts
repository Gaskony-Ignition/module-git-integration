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
    // What the shell adds or resizes later, with no draw of ours to follow it: its trial banner comes
    // with an answer of its own, after the page's last draw when the gateway is slow. Every element
    // from this one up to the scrolling box is watched, with what stands beside it.
    const resized = new ResizeObserver(measure);
    const watch = () => {
      resized.disconnect();
      let e: HTMLElement | null = ref.current;
      while (e && e !== document.body) {
        resized.observe(e);
        const parent: HTMLElement | null = e.parentElement;
        for (const s of Array.from(parent?.children ?? [])) {
          if (s !== e) resized.observe(s);
        }
        if (/(auto|scroll)/.test(getComputedStyle(e).overflowY)) break;
        e = parent;
      }
    };
    watch();
    // Something put beside one of them has no size to change yet: look again.
    const added = new MutationObserver(() => {
      watch();
      measure();
    });
    for (
      let e = ref.current?.parentElement;
      e && e !== document.body;
      e = e.parentElement
    ) {
      added.observe(e, { childList: true });
      if (/(auto|scroll)/.test(getComputedStyle(e).overflowY)) break;
    }
    return () => {
      window.removeEventListener("resize", measure);
      resized.disconnect();
      added.disconnect();
    };
  });
  return h;
};
