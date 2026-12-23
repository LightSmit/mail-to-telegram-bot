import { memo, useEffect, useMemo, useState } from 'react'

// Анимированное звездное небо за всем приложением. Рисуется кодом (ничего не скачивается),
// в светлой теме Telegram и при «уменьшить движение» выключается через CSS.

const STAR_COUNT = 70;

function makeStars() {
  let seed = 7;
  const random = () => {
    seed = (seed * 16807) % 2147483647;
    return seed / 2147483647;
  };
  return Array.from({ length: STAR_COUNT }, (_, index) => {
    const kind = random();
    return {
      id: index,
      className: kind < 0.2 ? 'star bright' : kind < 0.4 ? 'star blue' : kind < 0.65 ? 'star tiny' : 'star',
      style: {
        left: `${(random() * 100).toFixed(1)}%`,
        top: `${(random() * 110).toFixed(1)}%`,
        animationDuration: `${(2.5 + random() * 4).toFixed(1)}s`,
        animationDelay: `-${(random() * 6).toFixed(1)}s`,
      },
    };
  });
}

export const Sky = memo(function Sky() {
  const stars = useMemo(makeStars, []);
  const [paused, setPaused] = useState(() => document.hidden);
  useEffect(() => {
    const update = () => setPaused(document.hidden);
    document.addEventListener('visibilitychange', update);
    return () => document.removeEventListener('visibilitychange', update);
  }, []);
  return (
    <div className="sky" data-paused={paused} aria-hidden="true">
      <div className="sky-drift">
        <div className="nebula nebula-violet" />
        <div className="nebula nebula-blue" />
        {stars.map((star) => <i key={star.id} className={star.className} style={star.style} />)}
      </div>
    </div>
  );
});
