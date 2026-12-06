// SPDX-License-Identifier: Apache-2.0
//
// Actions of a table row (docs/15 §13.1, ADR-0010 C-271): at most one visible action (the one
// people use most) and a "⋯" button with the others in a menu, instead of three or four small
// buttons per row. Destructive items are red in the menu and come last; the caller still asks for
// confirmation. The menu is rendered in a portal at the button (fixed position), so a table cell's
// overflow never clips it; it follows its row while scrolling and closes on Esc, a click outside
// (Popup) or when the row leaves the viewport. It opens under the button, or above it when it does
// not fit under it and there is more room above (the last rows of a table at 1366x768), so every
// item stays reachable without scrolling the page first.
//
//   <RowActions label={actionsForUserLabel}
//     primary={{ label: editLabel, onClick: edit }}
//     items={[{ label: resetPasswordLabel, onClick: reset },
//             { label: deleteLabel, onClick: remove, danger: true }]} />
import { useEffect, useLayoutEffect, useRef, useState, type CSSProperties } from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';

import { NavIcon } from './NavIcon';
import { Popup } from './Popup';

import './controls.css';

export interface RowAction {
  readonly label: string;
  readonly onClick: () => void;
  readonly disabled?: boolean;
  /** Destructive (delete, revoke): red, placed last. */
  readonly danger?: boolean;
  readonly 'data-testid'?: string;
}

export interface RowActionsProps {
  /** Accessible name of the "⋯" button, naming the row ("Actions for app-01"). */
  readonly label: string;
  /** The one visible action. */
  readonly primary?: RowAction;
  /** The others, in the menu. */
  readonly items?: readonly RowAction[];
  readonly 'data-testid'?: string;
}

const MENU_GAP_PX = 4;

/**
 * Where the fixed menu goes for a trigger at `rect`, right-aligned with it: under it, or above it
 * when a menu of `menuHeight` px does not fit under it and there is more room above (0 before the
 * menu has been measured: under it).
 */
function menuPosition(rect: DOMRect, menuHeight = 0): CSSProperties {
  const right = Math.max(0, window.innerWidth - rect.right);
  const roomBelow = window.innerHeight - rect.bottom - MENU_GAP_PX;
  const roomAbove = rect.top - MENU_GAP_PX;
  if (menuHeight > roomBelow && roomAbove > roomBelow) {
    return {
      position: 'fixed',
      top: 'auto',
      bottom: window.innerHeight - rect.top + MENU_GAP_PX,
      left: 'auto',
      right,
    };
  }
  return { position: 'fixed', top: rect.bottom + MENU_GAP_PX, left: 'auto', right };
}

/** One visible action and a "⋯" menu. */
export function RowActions({ label, primary, items = [], 'data-testid': testId }: RowActionsProps) {
  const { t } = useTranslation();
  const trigger = useRef<HTMLButtonElement>(null);
  const menu = useRef<HTMLDivElement>(null);
  const [position, setPosition] = useState<CSSProperties | null>(null);
  const open = position !== null;

  // The first frame places the menu under the button; once it is laid out its height decides
  // whether it moves above (before paint, so it never flashes in the wrong place).
  useLayoutEffect(() => {
    if (!open) {
      return;
    }
    const button = trigger.current;
    const panel = menu.current;
    if (button === null || panel === null) {
      return;
    }
    const next = menuPosition(button.getBoundingClientRect(), panel.offsetHeight);
    if (next.bottom !== undefined) {
      setPosition((current) => (current === null || current.bottom !== undefined ? current : next));
    }
  }, [open]);
  // Destructive items last, the others in the caller's order.
  const ordered = [
    ...items.filter((item) => item.danger !== true),
    ...items.filter((item) => item.danger === true),
  ];

  useEffect(() => {
    if (!open) {
      return undefined;
    }
    // The menu is fixed to the viewport: while the page or the table scrolls (or a refetch moves
    // the row) it follows its trigger, and closes only once the trigger has left the viewport or
    // the page. Closing on every scroll made it vanish under the pointer.
    const follow = (): void => {
      const button = trigger.current;
      if (button === null || !button.isConnected) {
        setPosition(null);
        return;
      }
      const rect = button.getBoundingClientRect();
      if (rect.bottom < 0 || rect.top > window.innerHeight) {
        setPosition(null);
        return;
      }
      const height = menu.current?.offsetHeight ?? 0;
      setPosition((current) => (current === null ? null : menuPosition(rect, height)));
    };
    window.addEventListener('scroll', follow, true);
    window.addEventListener('resize', follow);
    return () => {
      window.removeEventListener('scroll', follow, true);
      window.removeEventListener('resize', follow);
    };
  }, [open]);

  const toggle = (): void => {
    if (open) {
      setPosition(null);
      return;
    }
    const rect = trigger.current?.getBoundingClientRect();
    if (rect === undefined) {
      return;
    }
    setPosition(menuPosition(rect));
  };

  return (
    <span className="row-actions" data-testid={testId}>
      {primary === undefined ? null : (
        <button
          type="button"
          className={`control-button control-button--dense${primary.danger === true ? ' control-button--danger' : ''}`}
          disabled={primary.disabled}
          onClick={primary.onClick}
          data-testid={primary['data-testid']}
        >
          {primary.label}
        </button>
      )}
      {ordered.length === 0 ? null : (
        <button
          ref={trigger}
          type="button"
          className="control-button control-button--dense control-button--icon row-actions__more"
          aria-label={label}
          aria-haspopup="menu"
          aria-expanded={open}
          title={t('component.rowActions.more')}
          onClick={toggle}
          data-testid="row-actions-more"
        >
          <span className="row-actions__icon" aria-hidden="true">
            <NavIcon name="more" />
          </span>
        </button>
      )}
      {open
        ? createPortal(
            <Popup
              open
              role="menu"
              label={label}
              align="end"
              triggerRef={trigger}
              onClose={() => {
                setPosition(null);
              }}
              className="row-actions__menu"
              style={position}
              panelRef={menu}
              data-testid="row-actions-menu"
            >
              {ordered.map((item) => (
                <button
                  key={item.label}
                  type="button"
                  role="menuitem"
                  className={`popup__menu-item${item.danger === true ? ' popup__menu-item--danger' : ''}`}
                  disabled={item.disabled}
                  onClick={() => {
                    setPosition(null);
                    item.onClick();
                  }}
                  data-testid={item['data-testid']}
                >
                  {item.label}
                </button>
              ))}
            </Popup>,
            document.body,
          )
        : null}
    </span>
  );
}
