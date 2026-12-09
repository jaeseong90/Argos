// SPDX-License-Identifier: Apache-2.0
//
// A small XML element reader for SQL Server showplan documents (docs/21 §8 (4), ADR-0011 C-306).
// It builds a plain object tree of elements and attributes only: no DOM, no DOMParser (an HTML
// and code sink under SEC-60), no entity expansion beyond the five predefined entities and
// character references, no DOCTYPE subset, no namespaces resolution (prefixes are dropped from
// local names). Text content is ignored: a showplan keeps everything the screen needs in
// attributes. A malformed document, or one beyond the element and depth limits, reads as null.

/** One element: its local name (prefix dropped), its attributes and its child elements. */
export interface XmlElement {
  readonly localName: string;
  readonly attributes: ReadonlyMap<string, string>;
  readonly children: XmlElement[];
}

/** Element and nesting limits of one document. */
export const XML_ELEMENTS_MAX = 50_000;
export const XML_DEPTH_MAX = 1_000;

const NAME = /[A-Za-z_:][-A-Za-z0-9_.:]*/y;
const ENTITY = /&(lt|gt|amp|quot|apos|#\d{1,7}|#x[0-9A-Fa-f]{1,6});/g;
const PREDEFINED: Readonly<Record<string, string>> = {
  lt: '<',
  gt: '>',
  amp: '&',
  quot: '"',
  apos: "'",
};

function localOf(qualified: string): string {
  const colon = qualified.lastIndexOf(':');
  return colon < 0 ? qualified : qualified.slice(colon + 1);
}

function decode(value: string): string {
  return value.replace(ENTITY, (whole, entity: string) => {
    const named = PREDEFINED[entity];
    if (named !== undefined) {
      return named;
    }
    const code = entity.startsWith('#x')
      ? Number.parseInt(entity.slice(2), 16)
      : Number.parseInt(entity.slice(1), 10);
    return Number.isFinite(code) && code > 0 && code <= 0x10ffff
      ? String.fromCodePoint(code)
      : whole;
  });
}

function isSpace(ch: string | undefined): boolean {
  return ch === ' ' || ch === '\n' || ch === '\r' || ch === '\t';
}

function nameAt(text: string, at: number): string | null {
  NAME.lastIndex = at;
  const match = NAME.exec(text);
  return match === null ? null : match[0];
}

/** The root element of an XML document, or null when the document cannot be read. */
export function parseXml(text: string): XmlElement | null {
  const stack: { readonly element: XmlElement; readonly name: string }[] = [];
  let root: XmlElement | null = null;
  let count = 0;
  let i = 0;
  const skipSpace = (): void => {
    while (isSpace(text[i])) {
      i += 1;
    }
  };
  // Skips a construct from `open` to `close`; false when it is not closed.
  const skip = (open: string, close: string): boolean => {
    const end = text.indexOf(close, i + open.length);
    if (end < 0) {
      return false;
    }
    i = end + close.length;
    return true;
  };
  for (;;) {
    const lt = text.indexOf('<', i);
    if (lt < 0) {
      break;
    }
    i = lt;
    if (text.startsWith('<!--', i)) {
      if (!skip('<!--', '-->')) {
        return null;
      }
      continue;
    }
    if (text.startsWith('<![CDATA[', i)) {
      if (!skip('<![CDATA[', ']]>')) {
        return null;
      }
      continue;
    }
    if (text.startsWith('<?', i)) {
      if (!skip('<?', '?>')) {
        return null;
      }
      continue;
    }
    if (text.startsWith('<!', i)) {
      // A DOCTYPE without an internal subset (a subset is not read: entities are not expanded).
      if (text.includes('[', i) && text.indexOf('[', i) < text.indexOf('>', i)) {
        return null;
      }
      if (!skip('<!', '>')) {
        return null;
      }
      continue;
    }
    if (text.startsWith('</', i)) {
      const name = nameAt(text, i + 2);
      const open = stack.pop();
      if (name === null || open === undefined || open.name !== name) {
        return null;
      }
      i += 2 + name.length;
      skipSpace();
      if (text[i] !== '>') {
        return null;
      }
      i += 1;
      continue;
    }
    const name = nameAt(text, i + 1);
    if (name === null) {
      return null;
    }
    i += 1 + name.length;
    const attributes = new Map<string, string>();
    let selfClosing = false;
    for (;;) {
      skipSpace();
      const ch = text[i];
      if (ch === undefined) {
        return null;
      }
      if (ch === '>') {
        i += 1;
        break;
      }
      if (ch === '/') {
        if (text[i + 1] !== '>') {
          return null;
        }
        selfClosing = true;
        i += 2;
        break;
      }
      const attribute = nameAt(text, i);
      if (attribute === null) {
        return null;
      }
      i += attribute.length;
      skipSpace();
      if (text[i] !== '=') {
        return null;
      }
      i += 1;
      skipSpace();
      const quote = text[i];
      if (quote !== '"' && quote !== "'") {
        return null;
      }
      const end = text.indexOf(quote, i + 1);
      if (end < 0) {
        return null;
      }
      attributes.set(localOf(attribute), decode(text.slice(i + 1, end)));
      i = end + 1;
    }
    count += 1;
    if (count > XML_ELEMENTS_MAX) {
      return null;
    }
    const element: XmlElement = { localName: localOf(name), attributes, children: [] };
    const parent = stack[stack.length - 1];
    if (parent === undefined) {
      if (root !== null) {
        return null;
      }
      root = element;
    } else {
      parent.element.children.push(element);
    }
    if (!selfClosing) {
      if (stack.length >= XML_DEPTH_MAX) {
        return null;
      }
      stack.push({ element, name });
    }
  }
  return stack.length === 0 ? root : null;
}

/** An attribute of an element, or null when it is absent. */
export function attr(element: XmlElement | null, name: string): string | null {
  return element?.attributes.get(name) ?? null;
}

/** The first element named `localName` below `element` (depth first), or null. */
export function firstDescendant(element: XmlElement, localName: string): XmlElement | null {
  for (const child of element.children) {
    if (child.localName === localName) {
      return child;
    }
    const found = firstDescendant(child, localName);
    if (found !== null) {
      return found;
    }
  }
  return null;
}
