// SPDX-License-Identifier: Apache-2.0
//
// The Argos mark: an XLog dot field on its axis with one slow (amber) point, the product's own
// picture of "every request is a point". Decorative: hidden from assistive technology, the
// surrounding link or heading carries the name. Presentation attributes and classes only (CSP,
// docs/16 §9.9).
import './brandMark.css';

export function BrandMark({ className }: { readonly className: string }) {
  return (
    <svg className={className} viewBox="0 0 40 40" aria-hidden="true" focusable="false">
      <rect width="40" height="40" rx="9" className="brand-mark__bg" />
      <path d="M8.5 31h23" className="brand-mark__axis" />
      <circle cx="12" cy="26.5" r="2.6" className="brand-mark__dot" />
      <circle cx="18" cy="24" r="2.6" className="brand-mark__dot" />
      <circle cx="24" cy="25.5" r="2.6" className="brand-mark__dot" />
      <circle cx="19.5" cy="16.5" r="2.2" className="brand-mark__dot" />
      <circle cx="28" cy="11.5" r="3.4" className="brand-mark__dot brand-mark__dot--hot" />
    </svg>
  );
}
