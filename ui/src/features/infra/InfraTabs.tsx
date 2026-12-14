// SPDX-License-Identifier: Apache-2.0
//
// A tab strip (`role=tablist`) for Administration > Integrations: arrows, Home and End move and
// open, the panel follows (the same keyboard model as the network screens' tabs, without their
// translations so the integrations route does not load the network namespace).
import { useRef, type KeyboardEvent } from 'react';

import './infra.css';

export interface InfraTab<T extends string> {
  readonly id: T;
  readonly label: string;
}

export function InfraTabs<T extends string>({
  tabs,
  value,
  onChange,
  label,
  idPrefix,
}: {
  readonly tabs: readonly InfraTab<T>[];
  readonly value: T;
  readonly onChange: (tab: T) => void;
  readonly label: string;
  readonly idPrefix: string;
}) {
  const refs = useRef<(HTMLButtonElement | null)[]>([]);
  const move = (event: KeyboardEvent<HTMLButtonElement>, index: number): void => {
    let next: number;
    switch (event.key) {
      case 'ArrowRight':
        next = (index + 1) % tabs.length;
        break;
      case 'ArrowLeft':
        next = (index - 1 + tabs.length) % tabs.length;
        break;
      case 'Home':
        next = 0;
        break;
      case 'End':
        next = tabs.length - 1;
        break;
      default:
        return;
    }
    event.preventDefault();
    const tab = tabs[next];
    if (tab !== undefined) {
      onChange(tab.id);
      refs.current[next]?.focus();
    }
  };
  return (
    <div className="infra-tabs" role="tablist" aria-label={label} data-testid={`${idPrefix}-tabs`}>
      {tabs.map((tab, index) => (
        <button
          key={tab.id}
          ref={(el) => {
            refs.current[index] = el;
          }}
          type="button"
          role="tab"
          id={`${idPrefix}-tab-${tab.id}`}
          aria-selected={tab.id === value}
          aria-controls={`${idPrefix}-panel`}
          tabIndex={tab.id === value ? 0 : -1}
          className="infra-tab"
          onClick={() => {
            onChange(tab.id);
          }}
          onKeyDown={(event) => {
            move(event, index);
          }}
          data-testid={`${idPrefix}-tab-${tab.id}`}
        >
          {tab.label}
        </button>
      ))}
    </div>
  );
}
