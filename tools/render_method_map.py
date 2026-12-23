#!/usr/bin/env python3
"""Manually render the README SVG, or the data of the docs page, from an Atlas JSON export.

python3 tools/render_method_map.py tracker.json images/method-map.svg --lang en --date 2026-10-28
python3 tools/render_method_map.py tracker.json docs/assets/method-map/data.json --date 2026-10-28
The JSON feeds the interactive map on docs/{pl,en}/reference/method-map.md (method-map.js).
No server, third-party packages or build integration required.
"""
import argparse
from collections import Counter
from datetime import date
from html import escape
import json
from pathlib import Path


COLORS = {
    'registered': '#39cdb2', 'stub_candidate': '#efb75d', 'missing': '#344255',
    'partial': '#b69aff', 'implemented': '#67aaff',
}
# Outline of a square: the crosscheck result, from the Atlas status of the method.
OUTLINES = {'differs': '#ff4d5e', 'unclear': '#c08bff', 'matches': '#8dff3a'}
TESTS = {'differs': 'differs', 'return_differs': 'differs', 'indirect_differs': 'unclear',
         'match': 'matches', 'indirect': 'matches', 'extra_return': 'matches'}
COPY = {
    'en': dict(title='Emulator method map',
               unit='One small square = one method within a type. Fill: registration in the emulator. Outline: test against the original engines.', types='groups', methods='type / method pairs',
               registered='Registered', stub_candidate='Emulator stub', missing='No registration',
               partial='Partial', implemented='Reviewed implementation',
               differs='Differs in tests', unclear='Difference, cause not isolated', matches='No difference in tests', tests='matching',
               unknown='No method data', metric='Registrations without stub flags / identified methods', nodata='No data', allmissing='No registrations', global_scope='COMMON METHODS', builtin_scope='@ STATEMENTS',
               snapshot='Snapshot', revision='Emulator revision'),
    'pl': dict(title='Mapa metod emulatora',
               unit='Jeden mały kwadrat = jedna metoda w obrębie typu. Wypełnienie: rejestracja w emulatorze. Obwódka: test na oryginalnych silnikach.', types='grup', methods='par typ / metoda',
               registered='Zarejestrowana', stub_candidate='Stub w emulatorze', missing='Brak rejestracji',
               partial='Częściowa', implemented='Przejrzana implementacja',
               differs='Różni się w testach', unclear='Różnica bez ustalonego sprawcy', matches='Bez różnicy w testach', tests='zgodne',
               unknown='Metody nierozpoznane', metric='Rejestracje bez flagi stubu / rozpoznane metody', nodata='Brak danych', allmissing='Brak rejestracji', global_scope='METODY WSPÓLNE', builtin_scope='INSTRUKCJE @',
               snapshot='Stan na', revision='Rewizja emulatora'),
}


def covered(t):
    return sum(m['status'] not in ('missing', 'stub_candidate') for m in t['methods'])


def test_result(method):
    """'matches', 'differs', 'unclear', or None for a method the crosscheck says nothing about."""
    if method['status'] == 'missing':
        return None
    return TESTS.get(method.get('crosscheck', {}).get('status'))


def groups(data):
    """Types A-Z; the common-methods (`*`) and `@` statement scopes sort before letters."""
    types = [t for t in data['types'] if t['name'] not in ('INSTANCE', 'VARIABLE')]
    return sorted(types, key=lambda t: t['name'])


def render(data, lang, stamp):
    c = COPY[lang]
    # INSTANCE is an emulator helper; CMC_Variable is a native base class, not a script type.
    types = groups(data)
    methods = [m for t in types for m in t['methods']]
    counts = Counter(m['status'] for m in methods)
    unknown = set(counts) - COLORS.keys()
    if unknown:
        raise ValueError(f'Unrecognized statuses: {unknown}')
    results = Counter(map(test_result, methods))
    width, margin, gap, columns = 1440, 40, 16, 5
    card_width = (width - 2 * margin - gap * (columns - 1)) // columns
    grid_columns, step, square = 16, 14, 11
    parts = []

    def text(x, y, value, size=14, fill='#a9bacd', weight=400):
        parts.append(f'<text x="{x}" y="{y}" font-size="{size}" fill="{fill}" font-weight="{weight}">{escape(str(value))}</text>')

    def rect(x, y, w, h, fill, radius=0, extra=''):
        parts.append(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{radius}" fill="{fill}" {extra}/>')

    def tile(x, y, size, fill, outline=None):
        """The outline stays inside the square, so neighbours keep their gap."""
        if outline:
            rect(x + 1, y + 1, size - 2, size - 2, fill, 1.5, f'stroke="{outline}" stroke-width="2"')
        else:
            rect(x, y, size, size, fill, 2)

    text(40, 64, c['title'], 36, '#edf4fc', 700)
    text(40, 96, c['unit'], 17)
    # Include any future review statuses without silently recoloring them.
    legend = [(s, COLORS[s], counts[s]) for s in COLORS if counts[s] or s in ('registered', 'stub_candidate', 'missing')]
    legend.append(('nodata', '#c4b5fd', sum(not t['methods'] for t in types)))
    rows = [legend[i:i + 4] for i in range(0, len(legend), 4)]
    if results.keys() - {None}:
        rows.append([(s, color, results[s]) for s, color in OUTLINES.items()])
    for j, row in enumerate(rows):
        for i, (status, color, count) in enumerate(row):
            x, y = 40 + i * 345, 134 + j * 30
            if status == 'nodata':
                rect(x, y - 11, 11, 11, 'none', 2, 'stroke="#c4b5fd" stroke-dasharray="2 2"')
            elif status in OUTLINES:
                tile(x, y - 11, square, COLORS['registered'], color)
            else:
                tile(x, y - 11, square, color)
            text(x + 21, y, f"{c[status]} · {count}", 15)
    y = 166 + (len(rows) - 1) * 30
    order = {s: i for i, s in enumerate(COLORS)}
    outline_order = {s: i for i, s in enumerate([*OUTLINES, None])}
    for start in range(0, len(types), columns):
        row = types[start:start + columns]
        heights = [max(100, 63 + ((len(t['methods']) + grid_columns - 1) // grid_columns) * step) for t in row]
        height = max(heights)
        for col, t in enumerate(row):
            x = margin + col * (card_width + gap)
            rect(x, y, card_width, height, '#191b31' if not t['methods'] else '#132031', 10,
                 'stroke="#9b87d5" stroke-dasharray="5 4"' if not t['methods'] else 'stroke="#29394c"')
            name = {'*': c['global_scope'], '@': c['builtin_scope']}.get(t['name'], t['name'])
            text(x + 16, y + 26, name, 12 if len(name) > 21 else 14, '#edf4fc', 700)
            n = len(t['methods'])
            text(x + 16, y + 46, f'{covered(t)} / {n} · {round(100 * covered(t) / n)}%' if n else c['nodata'], 12, '#a9bacd' if n else '#c4b5fd')
            tested = [r for r in map(test_result, t['methods']) if r]
            if tested:
                parts.append(f'<text x="{x + card_width - 16}" y="{y + 46}" font-size="12" fill="#a9bacd" text-anchor="end">'
                             f'{c["tests"]} {tested.count("matches")} / {len(tested)}</text>')
            if not t['methods']:
                text(x + 16, y + 79, '?', 24, '#c4b5fd', 700)
                text(x + 41, y + 76, c['unknown'], 12, '#c4b5fd')
            for i, m in enumerate(sorted(t['methods'], key=lambda m: (order[m['status']], outline_order[test_result(m)], m['name']))):
                sx, sy = x + 16 + (i % grid_columns) * step, y + 59 + (i // grid_columns) * step
                title = escape(f"{t['name']}.{m['name']} — {c[m['status']]}" + (f"; {c[test_result(m)]}" if test_result(m) else ''))
                parts.append(f'<g class="method" data-status="{m["status"]}"><title>{title}</title>')
                tile(sx, sy, square, COLORS[m['status']], OUTLINES.get(test_result(m)))
                parts.append('</g>')
        y += height + gap
    text(40, y + 23, f"{c['snapshot']}: {stamp}", 12, '#8297af')
    height = y + 50
    metadata = escape(json.dumps({'date': stamp, 'emulator': {k: v for k, v in data['emulator'].items() if k != 'root'},
                                 'types': len(types), 'methods': len(methods), 'statuses': counts}, ensure_ascii=False))
    return (f'<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" viewBox="0 0 {width} {height}" role="img" aria-labelledby="title desc">'
            f'<title id="title">{escape(c["title"])}</title><desc id="desc">{escape(c["unit"])}</desc>'
            f'<metadata>{metadata}</metadata><rect width="100%" height="100%" fill="#0b1420"/>'
            '<g font-family="DejaVu Sans,Arial,sans-serif">' + ''.join(parts) + '</g></svg>\n')


# Docs pages a card links to, where the reference names the type differently.
REFERENCE = Path(__file__).resolve().parents[1] / 'docs' / 'pl' / 'reference'
REFERENCE_ALIASES = {'BOOLEAN': 'BOOL'}


def reference_link(name):
    page = REFERENCE_ALIASES.get(name, name)
    return f'../{page}/' if (REFERENCE / f'{page}.md').exists() else None


def render_docs_data(data, stamp):
    """Dataset of the docs page: both languages' labels, statuses and the A-Z groups. Only
    presentation fields, no machine-local paths."""
    payload = {'date': stamp, 'emulator': {k: v for k, v in data['emulator'].items() if k in ('commit', 'dirty')},
               'copy': COPY, 'colors': COLORS,
               'types': [{'name': t['name'], 'ref': reference_link(t['name']),
                          'methods': [{k: m[k] for k in ('name', 'status')} for m in t['methods']]}
                         for t in groups(data)]}
    return json.dumps(payload, ensure_ascii=False, separators=(',', ':')) + '\n'


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('input', type=Path)
    p.add_argument('output', type=Path)
    p.add_argument('--lang', choices=COPY, default='en')
    p.add_argument('--date', default=date.today().isoformat())
    args = p.parse_args()
    data = json.loads(args.input.read_text())
    if args.output.suffix.lower() == '.json':
        args.output.write_text(render_docs_data(data, args.date), encoding='utf-8')
    else:
        args.output.write_text(render(data, args.lang, args.date), encoding='utf-8')


if __name__ == '__main__':
    main()
