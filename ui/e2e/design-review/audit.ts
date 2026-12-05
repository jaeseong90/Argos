// SPDX-License-Identifier: Apache-2.0
//
// Measurements the design review records next to each screenshot (ADR-0010 C-283 (3)): the font
// sizes of visible text, horizontal overflow at the viewport width, clipped text without a way to
// read it in full, and axe-core's colour-contrast result. They feed the audit list
// (docs/design/readability-audit.md); they are reference values, not test assertions.
import { AxeBuilder } from '@axe-core/playwright';
import type { Page } from '@playwright/test';

export interface TextSample {
  readonly size: number;
  readonly selector: string;
  readonly text: string;
}

export interface PageAudit {
  /** Visible text elements per computed font size in px. */
  readonly sizes: Record<string, number>;
  readonly minSize: number | null;
  /** Up to 12 samples of text below 12px and up to 12 of exactly 12px body-like text. */
  readonly below12: TextSample[];
  readonly at12: TextSample[];
  /** Page wider than the viewport (horizontal scroll). */
  readonly horizontalOverflow: number;
  /** Page taller than the viewport (vertical scroll), px. */
  readonly verticalOverflow: number;
  /** Elements that scroll sideways inside the page (a table wider than its card), with the overflow in px. */
  readonly innerScrollX: string[];
  /** Elements whose text is clipped (ellipsis or hidden overflow). */
  readonly clipped: number;
  readonly clippedSamples: TextSample[];
  /** Numeric table cells without tabular figures or not right-aligned. */
  readonly numericCellsMisaligned: number;
  readonly contrast: { readonly nodes: number; readonly samples: string[] };
}

/** Runs in the page: collects the text measurements. */
function measure(): Omit<PageAudit, 'contrast'> {
  const sizes: Record<string, number> = {};
  const below12: TextSample[] = [];
  const at12: TextSample[] = [];
  const clippedSamples: TextSample[] = [];
  let clipped = 0;
  let numericCellsMisaligned = 0;
  let minSize: number | null = null;
  const describe = (el: Element): string => {
    const cls =
      typeof el.className === 'string'
        ? el.className.trim().split(/\s+/).slice(0, 2).join('.')
        : '';
    const id = el.getAttribute('data-testid');
    return `${el.tagName.toLowerCase()}${cls === '' ? '' : `.${cls}`}${id === null ? '' : `[data-testid=${id}]`}`;
  };
  const visible = (el: Element): boolean => {
    const rect = el.getBoundingClientRect();
    if (rect.width === 0 || rect.height === 0) {
      return false;
    }
    const style = getComputedStyle(el);
    return style.visibility !== 'hidden' && style.display !== 'none' && Number(style.opacity) > 0;
  };
  const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_ELEMENT);
  for (let node = walker.nextNode(); node !== null; node = walker.nextNode()) {
    const el = node as HTMLElement;
    if (el.closest('.visually-hidden, [aria-hidden="true"], script, style, svg') !== null) {
      continue;
    }
    const ownText = Array.from(el.childNodes)
      .filter((c) => c.nodeType === Node.TEXT_NODE)
      .map((c) => c.textContent ?? '')
      .join('')
      .trim();
    if (ownText === '' || !visible(el)) {
      continue;
    }
    const style = getComputedStyle(el);
    const size = Math.round(Number.parseFloat(style.fontSize) * 10) / 10;
    sizes[String(size)] = (sizes[String(size)] ?? 0) + 1;
    minSize = minSize === null ? size : Math.min(minSize, size);
    const sample = { size, selector: describe(el), text: ownText.slice(0, 60) };
    if (size < 12 && below12.length < 12) {
      below12.push(sample);
    } else if (size === 12 && at12.length < 12) {
      at12.push(sample);
    }
    const clips =
      (style.textOverflow === 'ellipsis' || style.overflow === 'hidden') &&
      el.scrollWidth > el.clientWidth + 1;
    if (clips) {
      clipped += 1;
      if (clippedSamples.length < 12) {
        clippedSamples.push(sample);
      }
    }
    if (
      (el.tagName === 'TD' || el.closest('td') !== null) &&
      /^[−\-+]?[\d,.]+\s?(ms|s|%|\/s|KiB|MiB|GiB|B)?$/.test(ownText)
    ) {
      const cell = el.closest('td') ?? el;
      const cellStyle = getComputedStyle(cell);
      if (
        !style.fontVariantNumeric.includes('tabular-nums') ||
        !['right', 'end'].includes(cellStyle.textAlign)
      ) {
        numericCellsMisaligned += 1;
      }
    }
  }
  const innerScrollX: string[] = [];
  for (const el of document.querySelectorAll('body *')) {
    const style = getComputedStyle(el);
    if (
      /(auto|scroll)/.test(style.overflowX) &&
      el.scrollWidth > el.clientWidth + 1 &&
      visible(el)
    ) {
      innerScrollX.push(`${describe(el)} +${String(el.scrollWidth - el.clientWidth)}px`);
    }
  }
  return {
    innerScrollX: innerScrollX.slice(0, 8),
    sizes,
    minSize,
    below12,
    at12,
    horizontalOverflow: Math.max(
      0,
      document.documentElement.scrollWidth - document.documentElement.clientWidth,
    ),
    verticalOverflow: Math.max(
      0,
      document.documentElement.scrollHeight - document.documentElement.clientHeight,
    ),
    clipped,
    clippedSamples,
    numericCellsMisaligned,
  };
}

export async function auditPage(page: Page, contrast: boolean): Promise<PageAudit> {
  const text = await page.evaluate(measure);
  let result: PageAudit['contrast'] = { nodes: 0, samples: [] };
  if (contrast) {
    const axe = await new AxeBuilder({ page }).withRules(['color-contrast']).analyze();
    const nodes = axe.violations.flatMap((v) => v.nodes);
    result = {
      nodes: nodes.length,
      samples: nodes.slice(0, 8).map((n) => {
        const data = n.any[0]?.data as
          | { contrastRatio?: number; fgColor?: string; bgColor?: string; fontSize?: string }
          | undefined;
        const ratio = data?.contrastRatio === undefined ? '?' : data.contrastRatio.toFixed(2);
        return `${n.target.join(' ')} ${ratio}:1 ${data?.fgColor ?? ''} on ${data?.bgColor ?? ''} ${data?.fontSize ?? ''}`;
      }),
    };
  }
  return { ...text, contrast: result };
}
