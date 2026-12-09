// SPDX-License-Identifier: Apache-2.0
//
// "How to read this screen" of the active transactions screen (docs/15 §9.6, ADR-0010 C-271 round
// 2). In-house finding: on a quiet application (one request every ~50 s, ~10 ms each) the list is
// always empty and people could not tell what the screen is for. The guide says what is shown
// (requests still running when the 5-second snapshot is taken, grouped by elapsed-time bands), what
// each state means in plain words, that an empty list is the healthy normal and when it fills up.
// Round 3: an info button in the page header opens it (the bars and the list come first). Constant
// UI text only.
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { ACTIVE_STATES } from '../../api/active';
import { NavIcon } from '../../components/NavIcon';
import { Popup } from '../../components/Popup';

import { STATE_LABEL_KEYS } from './labels';

const STATE_HELP_KEYS = {
  SQL: 'active:guide.state.SQL',
  FETCH: 'active:guide.state.FETCH',
  HTTP: 'active:guide.state.HTTP',
  DBC: 'active:guide.state.DBC',
  METHOD: 'active:guide.state.METHOD',
  ASYNC: 'active:guide.state.ASYNC',
} as const;

function GuideBody() {
  const { t } = useTranslation(['common', 'active']);
  return (
    <div className="active-guide__body">
      <p className="active-guide__text">{t('active:guide.what')}</p>
      <dl className="active-guide__states" data-testid="active-guide-states">
        {ACTIVE_STATES.map((code) => (
          <div key={code} className="active-guide__state">
            <dt>{t(STATE_LABEL_KEYS[code])}</dt>
            <dd>{t(STATE_HELP_KEYS[code])}</dd>
          </div>
        ))}
      </dl>
      <p className="active-guide__text">
        <strong>{t('active:guide.whenTitle')}</strong> {t('active:guide.when')}
      </p>
    </div>
  );
}

/**
 * "How to read this screen" as an info button in the page header (ADR-0010 C-271 round 3): the
 * screen is an instrument first, the explanation one click away. The panel opens under the button
 * and closes on Esc or an outside click (Popup).
 */
export function ActiveGuide() {
  const { t } = useTranslation(['common', 'active']);
  const trigger = useRef<HTMLButtonElement>(null);
  const [open, setOpen] = useState(false);
  return (
    <span className="active-guide-anchor">
      <button
        ref={trigger}
        type="button"
        className="control-button active-guide__button"
        aria-expanded={open}
        aria-haspopup="dialog"
        onClick={() => {
          setOpen(!open);
        }}
        data-testid="active-guide-button"
      >
        <span className="active-guide__icon" aria-hidden="true">
          <NavIcon name="notice-info" />
        </span>
        {t('active:guide.title')}
      </button>
      <Popup
        open={open}
        onClose={() => {
          setOpen(false);
        }}
        label={t('active:guide.title')}
        triggerRef={trigger}
        align="end"
        className="active-guide"
        data-testid="active-guide"
      >
        <h2 className="active-guide__title">{t('active:guide.title')}</h2>
        <GuideBody />
      </Popup>
    </span>
  );
}
