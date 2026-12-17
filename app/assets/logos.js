// Retro Antenna logos: one definition for the page (Settings → Display) and for the TV home-screen icon / banner.
// After a change run:  node tools/gen-logos.js   (writes res/drawable/icon_*.xml, banner_*.xml, the manifest aliases, MainActivity.ICONS)
// An icon's name is <shape>_<colour>. Shapes are drawn on a 48×48 grid; each part names the palette role it is painted with.
(function () {
  const c = (x, y, r) => `M${x - r},${y}a${r},${r} 0 1,0 ${2 * r},0a${r},${r} 0 1,0 ${-2 * r},0z`;
  const rr = (x, y, w, h, r) => `M${x + r},${y}h${w - 2 * r}a${r},${r} 0 0,1 ${r},${r}v${h - 2 * r}a${r},${r} 0 0,1 ${-r},${r}h${-(w - 2 * r)}a${r},${r} 0 0,1 ${-r},${-r}v${-(h - 2 * r)}a${r},${r} 0 0,1 ${r},${-r}z`;
  // the retro TV every retro shape shares: feet, cabinet, screen, two knobs
  const tv = [
    ['f', rr(13, 37, 4, 6, 1.5), 'line'], ['f', rr(31, 37, 4, 6, 1.5), 'line'],
    ['f', rr(8, 15, 32, 24, 7), 'body'], ['f', rr(12, 19, 19, 16, 4), 'screen'],
    ['f', c(35.5, 23, 2), 'screen'], ['f', c(35.5, 31, 2), 'pop'],
  ];
  const ears = [['s', 'M19,15L13,6', 'line', 2.4], ['s', 'M29,15L36,5', 'line', 2.4], ['f', c(13, 6, 2.3), 'line'], ['f', c(36, 5, 2.3), 'line']];
  const play = ['f', 'M19,23.2L25.5,27L19,30.8Z', 'pop'];
  window.ZLOGO = {
    shapes: {
      antenna: { name: 'Antenna', parts: [...ears, ...tv, play] },
      smile: { name: 'Smile', parts: [...ears, ...tv, ['f', c(18.3, 25, 1.7), 'body'], ['f', c(24.7, 25, 1.7), 'body'], ['s', 'M17.6,29.2Q21.5,32.8 25.4,29.2', 'pop', 2]] },
      signal: { name: 'Signal', parts: [['s', 'M24,15V9', 'line', 2.4], ['f', c(24, 8, 2.4), 'line'],
        ['s', 'M18.6,3.6A7,7 0 0,0 18.6,12.4', 'line', 2], ['s', 'M29.4,3.6A7,7 0 0,1 29.4,12.4', 'line', 2], ...tv, play] },
      wink: { name: 'Wink', parts: [...ears, ...tv, ['s', 'M16.7,25.4Q18.3,23.6 19.9,25.4', 'body', 1.5], ['f', c(24.7, 25, 1.7), 'body'], ['s', 'M17.6,29.2Q21.5,32.8 25.4,29.2', 'pop', 2]] },
      bars: { name: 'Test card', parts: [...ears, ...tv, ...[13.5, 16.7, 19.9, 23.1, 26.3].map((x, i) => ['f', rr(x, 20.5, 3.2, 13, 0.8), i % 2 ? 'pop' : 'body'])] },
    },
    // bg = icon background, body = TV cabinet, screen = the dark screen, line = antennas and feet, pop = play / knob / smile,
    // accent = the colour of focus and buttons in the app and the player
    colours: {
      coral: { name: 'Coral', bg: '#E8603C', body: '#FFF1E8', screen: '#3B1A0E', line: '#3B1A0E', pop: '#E8603C', accent: '#e8603c' },
      sky: { name: 'Sky', bg: '#2E6BFF', body: '#EEF3FF', screen: '#0B1E4D', line: '#0B1E4D', pop: '#2E6BFF', accent: '#3a74ff' },
      mint: { name: 'Mint', bg: '#12A27A', body: '#EBFFF7', screen: '#053B2C', line: '#053B2C', pop: '#12A27A', accent: '#10b981' },
      grape: { name: 'Grape', bg: '#7C3AED', body: '#F4EEFF', screen: '#24104F', line: '#24104F', pop: '#7C3AED', accent: '#8b5cf6' },
      sun: { name: 'Sun', bg: '#F2A900', body: '#FFF9E6', screen: '#3A2800', line: '#3A2800', pop: '#E07B00', accent: '#f59e0b' },
      rose: { name: 'Rose', bg: '#E2457A', body: '#FFEFF4', screen: '#4B1528', line: '#4B1528', pop: '#E2457A', accent: '#ec4899' },
      night: { name: 'Night', bg: '#141A26', body: '#E8EAF0', screen: '#05070C', line: '#C9CED9', pop: '#FF4D4D', accent: '#ef4444' },
    },
    def: 'antenna_coral',
    // icons of earlier versions → the closest retro TV (v2.0–2.4 names; v2.5–2.7 play_* / bolt_* in any colour)
    legacy: { classic: 'antenna_sky', zap: 'antenna_coral', screen: 'antenna_mint', mono: 'antenna_night', circle: 'antenna_grape',
      ...Object.fromEntries(['coral', 'sky', 'mint', 'grape', 'sun', 'rose', 'night'].flatMap((k) => [['play_' + k, 'antenna_' + k], ['bolt_' + k, 'antenna_' + k]])) },
  };
})();
