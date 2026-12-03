// SPDX-License-Identifier: Apache-2.0
//
// Loading skeleton of the service hub in the shape of its cards (docs/15 §13.1 "카드 모양 그대로의
// 스켈레톤"): four signal cards, the time and distribution cards, the tabs and the dependencies.
// Grey bars with a subtle pulse that stops under prefers-reduced-motion (serviceHub.css).
function Bar({ variant }: { readonly variant: 'title' | 'value' | 'spark' | 'plot' | 'row' }) {
  return <span className={`hub-skeleton__bar hub-skeleton__bar--${variant}`} />;
}

export function HubSkeleton() {
  return (
    <div className="hub-skeleton" aria-hidden="true">
      <div className="hub-signals">
        {[0, 1, 2, 3].map((index) => (
          <div key={index} className="hub-card hub-signal">
            <Bar variant="title" />
            <Bar variant="value" />
            <Bar variant="spark" />
          </div>
        ))}
      </div>
      <div className="hub-pair">
        {[0, 1].map((index) => (
          <div key={index} className="hub-card">
            <Bar variant="title" />
            <Bar variant="plot" />
          </div>
        ))}
      </div>
      <div className="hub-main">
        <div className="hub-card">
          <Bar variant="title" />
          {[0, 1, 2, 3, 4].map((index) => (
            <Bar key={index} variant="row" />
          ))}
        </div>
        <div className="hub-card">
          <Bar variant="title" />
          {[0, 1, 2].map((index) => (
            <Bar key={index} variant="row" />
          ))}
        </div>
      </div>
    </div>
  );
}
