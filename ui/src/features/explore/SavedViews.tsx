// SPDX-License-Identifier: Apache-2.0
//
// "Save view" of the transaction explorer (docs/15 §9.13 "보기 저장"): a small dialog to name the
// current conditions and save them, and the saved views of this application (open, delete). Views
// are a viewer preference in this browser's storage (model/views.ts: argos.ui.*, no user id or
// remote IP conditions, bounded); when storage fails the views live until the page is left and the
// dialog says so. View names are the viewer's own text, still rendered through SafeText.
import { useRef, useState, type SubmitEvent } from 'react';
import { useTranslation } from 'react-i18next';

import { untrusted } from '../../api/untrusted';
import { Popup } from '../../components/Popup';
import { SafeLink } from '../../components/SafeLink';
import { SafeText } from '../../components/SafeText';
import type { XLogState } from '../../state/urlState';

import {
  cleanViewName,
  readViews,
  VIEW_NAME_MAX,
  viewHref,
  viewQuery,
  viewsOf,
  withoutView,
  withView,
  writeViews,
  type SavedView,
} from './model/views';

export interface SavedViewsProps {
  readonly appId: number;
  readonly state: XLogState;
  readonly onNavigate: (path: string) => void;
  /** Clock of the saved time (tests). */
  readonly now?: () => number;
}

type Feedback =
  | { readonly kind: 'saved'; readonly name: string; readonly dropped: boolean }
  | { readonly kind: 'storageFailed' }
  | { readonly kind: 'nameRequired' }
  | null;

export function SavedViews({ appId, state, onNavigate, now = Date.now }: SavedViewsProps) {
  const { t } = useTranslation(['common', 'explore']);
  const [open, setOpen] = useState(false);
  const [views, setViews] = useState<SavedView[]>(() => readViews());
  const [name, setName] = useState('');
  const [feedback, setFeedback] = useState<Feedback>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const mine = viewsOf(views, appId);

  const store = (next: SavedView[]): boolean => {
    setViews(next);
    return writeViews(next);
  };

  const save = (event: SubmitEvent): void => {
    event.preventDefault();
    const cleaned = cleanViewName(name);
    if (cleaned === null) {
      setFeedback({ kind: 'nameRequired' });
      return;
    }
    const { query, dropped } = viewQuery(state);
    const stored = store(withView(views, { name: cleaned, appId, query, savedAt: now() }));
    setName('');
    setFeedback(stored ? { kind: 'saved', name: cleaned, dropped } : { kind: 'storageFailed' });
  };

  return (
    <span className="explore-views">
      <button
        ref={triggerRef}
        type="button"
        className="control-button"
        aria-haspopup="dialog"
        aria-expanded={open}
        onClick={() => {
          // Another tab may have saved views since: read them again (storage failing keeps ours).
          const stored = readViews();
          setViews(stored.length > 0 ? stored : views);
          setFeedback(null);
          setOpen((current) => !current);
        }}
        data-testid="explore-views-open"
      >
        {t('explore:views.save')}
      </button>
      <Popup
        open={open}
        onClose={() => {
          setOpen(false);
        }}
        label={t('explore:views.title')}
        triggerRef={triggerRef}
        align="end"
        className="explore-views__popup"
        data-testid="explore-views"
      >
        <form className="popup__form" onSubmit={save}>
          <label className="popup__field">
            <span>{t('explore:views.name')}</span>
            <input
              type="text"
              value={name}
              maxLength={VIEW_NAME_MAX}
              onChange={(event) => {
                setName(event.target.value);
              }}
              data-testid="explore-views-name"
            />
          </label>
          <div className="popup__actions">
            <button
              type="submit"
              className="control-button control-button--primary"
              data-testid="explore-views-save"
            >
              {t('explore:views.saveAction')}
            </button>
          </div>
        </form>
        <p
          className="explore-muted"
          role="status"
          aria-live="polite"
          data-testid="explore-views-status"
        >
          {feedback === null ? null : feedback.kind === 'saved' ? (
            <>
              {t('explore:views.saved')} <SafeText value={untrusted(feedback.name)} />
              {feedback.dropped ? <> {t('explore:views.dropped')}</> : null}
            </>
          ) : feedback.kind === 'storageFailed' ? (
            t('explore:views.storageFailed')
          ) : (
            t('explore:views.nameRequired')
          )}
        </p>
        <h3 className="explore-views__title">{t('explore:views.title')}</h3>
        {mine.length === 0 ? (
          <p className="explore-muted" data-testid="explore-views-none">
            {t('explore:views.none')}
          </p>
        ) : (
          <ul className="explore-views__list" data-testid="explore-views-list">
            {mine.map((view) => (
              <li key={view.name} className="explore-views__item" data-testid="explore-view">
                <SafeLink
                  href={viewHref(view)}
                  onNavigate={(path) => {
                    setOpen(false);
                    onNavigate(path);
                  }}
                  data-testid="explore-view-open"
                >
                  <SafeText value={untrusted(view.name)} />
                </SafeLink>
                <button
                  type="button"
                  className="control-button control-button--icon"
                  onClick={() => {
                    store(withoutView(views, appId, view.name));
                  }}
                  data-testid="explore-view-delete"
                >
                  <span aria-hidden="true">×</span>
                  <span className="visually-hidden">
                    {t('explore:views.delete')} <SafeText value={untrusted(view.name)} />
                  </span>
                </button>
              </li>
            ))}
          </ul>
        )}
        <p className="explore-muted">{t('explore:views.note')}</p>
      </Popup>
    </span>
  );
}
