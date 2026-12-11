/** scrollHeight includes padding. The stylesheet caps the result at eight lines or 25dvh. */
export function sizeComposer(input: HTMLTextAreaElement) {
  if (!input.clientWidth) return;
  input.style.height = "0";
  input.style.height = input.scrollHeight + "px";
}

/** Reflow wrapped drafts when switching between the dock and the history layout. */
export function watchComposer(input: HTMLTextAreaElement) {
  let width = -1;
  const observer = new ResizeObserver(([entry]) => {
    if (entry.contentRect.width === width) return;
    width = entry.contentRect.width;
    sizeComposer(input);
  });
  observer.observe(input);
  return () => observer.disconnect();
}

export function containAssistantTab(event: KeyboardEvent, panel: HTMLElement) {
  if (event.key !== "Tab") return;
  const controls = Array.from(panel.querySelectorAll<HTMLElement>(
    'a[href],button,input,select,textarea,summary,[tabindex]'
  )).filter(node => node.tabIndex >= 0 && !node.matches(":disabled") && !node.closest("[inert]") &&
    node.getClientRects().length && getComputedStyle(node).visibility === "visible");
  const first = controls[0], last = controls.at(-1);
  if (!first || !last) return;
  const active = (panel.getRootNode() as Document | ShadowRoot).activeElement;
  if (active === (event.shiftKey ? first : last)) {
    event.preventDefault();
    (event.shiftKey ? last : first).focus();
  }
}

export function closeFocusedDetails(event: KeyboardEvent) {
  const details = event.target instanceof Element ? event.target.closest("details[open]") : null;
  if (!details) return false;
  details.removeAttribute("open");
  details.querySelector("summary")?.focus({preventScroll:true});
  return true;
}
