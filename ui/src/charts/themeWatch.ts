// SPDX-License-Identifier: Apache-2.0
//
// Theme changes for canvas drawings (ADR-0010 C-271 (1)): the theme is applied by redefining the
// tokens under `:root[data-theme]` (or by following the system's colour scheme), which stylesheets
// pick up by themselves but a canvas does not. Charts read their colours when they draw
// (resolveColor), so they only need to draw again: watchTheme calls back on a change of the root's
// `data-theme` or `class` attribute and of `prefers-color-scheme`.

/** The media query of the system colour scheme. */
export const DARK_SCHEME_QUERY = '(prefers-color-scheme: dark)';

/** Calls `onChange` whenever the theme may have changed; returns the function that stops it. */
export function watchTheme(onChange: () => void): () => void {
  if (typeof window === 'undefined' || typeof document === 'undefined') {
    return () => undefined;
  }
  const observer =
    typeof MutationObserver === 'function'
      ? new MutationObserver(() => {
          onChange();
        })
      : null;
  observer?.observe(document.documentElement, {
    attributes: true,
    attributeFilter: ['data-theme', 'class'],
  });
  const media =
    typeof window.matchMedia === 'function' ? window.matchMedia(DARK_SCHEME_QUERY) : null;
  const listener = (): void => {
    onChange();
  };
  // Old engines (and some test doubles) have no addEventListener on MediaQueryList.
  const canListen = media !== null && typeof media.addEventListener === 'function';
  if (canListen) {
    media.addEventListener('change', listener);
  }
  return () => {
    observer?.disconnect();
    if (canListen) {
      media.removeEventListener('change', listener);
    }
  };
}
