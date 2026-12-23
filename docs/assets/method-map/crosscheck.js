/* Results of the engine crosscheck for docs/{pl,en}/emulator/divergences.md, from crosscheck.json
   next to this script (tools/refresh_method_map.py). Fills #crosscheck-families, #crosscheck-differences,
   #crosscheck-queue and #crosscheck-extra where a page has them. */
(function () {
  'use strict';
  const source = document.currentScript && document.currentScript.src;
  const WORDS = {
    pl: {failed: 'Nie udało się wczytać wyników testów', locale: 'pl', engines: 'silniki', pairs: 'pary', pair: 'par',
         snapshot: 'Stan na', cases: 'przypadki', games: 'Gry', of: 'z', places: 'miejsca', original: 'Oryginał', emulator: 'Emulator',
         when: 'gdy', nothing: 'nic', empty: '(pusty tekst)', absent: 'silnik nie ma tej metody', other: 'Inne', common: 'wspólna',
         untested: 'Metody bez wyniku testu', shared: 'Różnice bez ustalonego sprawcy', count: 'Metody z różnicą',
         kinds: {match: 'Pełna zgodność', extra: 'Tylko nadmiarowy zwrot', return: 'Inny zwracany wynik', state: 'Inny stan zmiennych',
                 not_run: 'Emulator nie wykonał wywołania', skipped: 'Bez porównania'},
         marks: {match: 'Zgodna w testach', extra: 'Tylko nadmiarowy zwrot', return: 'Inny zwracany wynik', state: 'Inny stan zmiennych',
                 shared: 'Różnica bez ustalonego sprawcy', none: 'Bez wyniku testu'}},
    en: {failed: 'Could not load the test results', locale: 'en', engines: 'engines', pairs: 'pairs', pair: 'pairs',
         snapshot: 'Snapshot', cases: 'cases', games: 'Games', of: 'of', places: 'places', original: 'Original', emulator: 'Emulator',
         when: 'when', nothing: 'nothing', empty: '(empty text)', absent: 'the engine has no such method', other: 'Other', common: 'common',
         untested: 'Methods without a test result', shared: 'Differences with no isolated cause', count: 'Methods with a difference',
         kinds: {match: 'Full match', extra: 'Only an extra return value', return: 'Different return value', state: 'Different variable state',
                 not_run: 'The emulator did not run the call', skipped: 'Not compared'},
         marks: {match: 'Matches in tests', extra: 'Only an extra return value', return: 'Different return value', state: 'Different variable state',
                 shared: 'Difference, cause not isolated', none: 'No test result'}},
  };
  const MARK = {differs: 'state', return_differs: 'return', indirect_differs: 'shared', extra_return: 'extra',
                match: 'match', indirect: 'match', inconclusive: 'none', untested: 'none'};
  const SIGN = {match: '✓', extra: '≈', return: '↩', state: '≠', shared: '?', none: '–'};

  function node(tag, cls, ...children) {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    e.append(...children.filter(c => c !== null && c !== undefined).map(c => typeof c === 'number' ? String(c) : c));
    return e;
  }

  function init() {
    const roots = ['families', 'differences', 'queue', 'extra'].map(n => document.getElementById('crosscheck-' + n));
    if (!roots.some(r => r && !r.dataset.ready)) return;
    roots.forEach(r => { if (r) r.dataset.ready = '1'; });
    const w = WORDS[(document.documentElement.lang || '').toLowerCase().startsWith('pl') ? 'pl' : 'en'];
    const number = n => n.toLocaleString(w.locale);
    const title = api => api.replace(/^\*\./, w.common + ' ').replace(/^@\./, '@');
    const legend = (entries, signs) => node('div', 'cc-legend', ...entries.map(([k, text]) =>
      node('span', '', node('i', 'cc-swatch cc-' + k, signs ? SIGN[k] : ''), text)));

    function families(root, d) {
      root.append(node('p', 'cc-muted', w.snapshot + ': ' + d.date + ' · ' + w.cases + ': ' + d.cases + ' · ' + w.engines + ': ' +
        Object.values(d.engines).reduce((a, b) => a + b, 0)), legend(Object.entries(w.kinds)));
      for (const f of d.families) {
        const total = Object.values(d.pairs[f]).reduce((a, b) => a + b, 0), bar = node('div', 'cc-bar');
        for (const kind of Object.keys(w.kinds)) {
          const n = d.pairs[f][kind] || 0, share = 100 * n / total;
          if (!n) continue;
          const part = node('span', 'cc-' + kind, share >= 5 ? Math.round(share) + '%' : '');
          part.style.width = share + '%';
          part.title = w.kinds[kind] + ': ' + number(n) + ' ' + w.pair + ' (' + share.toLocaleString(w.locale, {maximumFractionDigits: 1}) + '%)';
          bar.append(part);
        }
        root.append(node('div', 'cc-family', node('div', '', node('strong', '', f),
          node('span', 'cc-muted', w.engines + ': ' + d.engines[f] + ', ' + w.pairs + ': ' + number(total))), bar));
      }
    }

    function value(v, other) {
      if (!v) return w.nothing;
      return node('span', '', node('code', '', v[0] === '' ? w.empty : v[0].replace(/\n/g, '⏎')),
        other && other[1] === v[1] ? null : ' ' + v[1]);
    }

    function difference(d, r) {
      const m = d.methods[r.method], name = node('strong', '', title(r.method));
      const cells = node('div', 'cc-cells', ...d.families.map(f => {
        const k = m.families[f] && MARK[m.families[f]], cell = node('i', k ? 'cc-' + k : 'cc-absent', k ? SIGN[k] : '');
        cell.setAttribute('role', 'img');
        cell.title = f + ': ' + (k ? w.marks[k] : w.absent);
        cell.setAttribute('aria-label', cell.title);
        return node('div', '', cell, f.replace('Piklib ', '').replace('BlooMoo', 'BM'));
      }));
      const example = node('div', '');
      if (r.call) {
        const start = r.start ? node('span', 'cc-muted', ' ' + w.when + ' ' + r.var + ' = ', node('code', '', r.start)) : null;
        example.append(node('dl', 'cc-example', node('dt', '', r.family), node('dd', '', node('code', '', r.call), start),
          node('dt', '', w.original), node('dd', '', value(r.original, r.emulator)),
          node('dt', '', w.emulator), node('dd', '', value(r.emulator, r.original))));
      }
      if (r[w.locale]) example.append(node('p', '', r[w.locale]));
      let heading = name;
      if (r.ref) { heading = node('a', '', name); heading.href = '../' + r.ref.replace(/^\.\.\//, '../reference/'); }
      return node('div', 'cc-row', node('div', '', heading, node('span', 'cc-muted', w.games + ': ' + m.games + ' ' + w.of + ' ' + d.games + ', ' +
        w.places + ': ' + number(m.places))), cells, example);
    }

    function differences(root, d) {
      root.append(node('p', '', node('strong', '', w.count + ': ' + d.rows.length)), legend(Object.entries(w.marks), true));
      const all = [...d.groups, {id: 'other', pl: w.other, en: w.other}];
      for (const g of all) {
        const rows = d.rows.filter(r => r.group === g.id).sort((a, b) => d.methods[b.method].places - d.methods[a.method].places);
        if (!rows.length) continue;
        root.append(node('h3', '', g[w.locale] + ' · ' + rows.length), node('p', 'cc-muted', g['text_' + w.locale] || ''),
          ...rows.map(r => difference(d, r)));
      }
    }

    function bars(d, kind, heading, limit) {
      const rows = Object.entries(d.methods).filter(([, m]) => MARK[m.status] === kind && m.places)
        .sort((a, b) => b[1].places - a[1].places).slice(0, limit);
      const list = node('div', 'cc-bars');
      for (const [api, m] of rows) {
        const bar = node('i', 'cc-' + kind);
        bar.style.width = Math.max(.6, 100 * m.places / rows[0][1].places) + '%';
        list.append(node('span', '', title(api)), node('span', 'cc-track', bar), node('span', 'cc-number', number(m.places)));
      }
      return node('div', '', node('h3', '', heading), list);
    }

    const parts = [families, differences,
      (root, d) => root.append(node('div', 'cc-columns', bars(d, 'none', w.untested, 18), bars(d, 'shared', w.shared, 18))),
      (root, d) => root.append(...d.families.filter(f => (d.outside[f] || []).length).map(f =>
        node('p', '', node('strong', '', f + ' · ' + d.outside[f].length + ': '), d.outside[f].map(title).join(', '))))];
    fetch(new URL('crosscheck.json', source))
      .then(r => { if (!r.ok) throw new Error('HTTP ' + r.status); return r.json(); })
      .then(d => roots.forEach((r, i) => { if (r) parts[i](r, d); }))
      .catch(e => roots.forEach(r => { if (r) r.replaceChildren(node('p', '', w.failed + ': ' + e.message)); }));
  }

  if (window.document$ && typeof window.document$.subscribe === 'function') window.document$.subscribe(init);
  else init();
})();
