// SPDX-License-Identifier: Apache-2.0
//
// Note widget (docs/15 §9.14 "메모(일반 텍스트, 마크다운·HTML 해석 없음)"): the note's text as one
// text node through SafeText, line breaks kept by CSS (white-space: pre-wrap). Nothing in it is
// interpreted: `<b>` stays the five characters "<b>", a URL is not a link (docs/16 §9).
import { useTranslation } from 'react-i18next';

import { SafeText } from '../../../components/SafeText';

export function NoteWidget({ text }: { readonly text: string }) {
  const { t } = useTranslation(['common', 'dashboards']);
  if (text.trim() === '') {
    return <p className="cdash-muted cdash-note">{t('dashboards:widget.emptyNote')}</p>;
  }
  return (
    <div className="cdash-note" data-testid="cdash-widget-note">
      <SafeText value={text} maxLines={0} showTitle={false} className="cdash-note__text" />
    </div>
  );
}
