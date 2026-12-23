#!/usr/bin/env python3
"""SVG with percentage bars for the README: how many methods the emulator covers and how its
results compare with the original engines. Called by tools/refresh_method_map.py."""
from collections import Counter
from html import escape

from render_method_map import COLORS, OUTLINES, groups, test_result

NONE = '#4a586b'
COPY = {
    'en': dict(title='Emulator progress', total='All methods', present='In the emulator', engines='engines', methods='methods', pairs='pairs', snapshot='Snapshot',
               coverage='Method coverage', coverage_text='Methods found in the original engines. "All methods" also counts scene modules.',
               quality='Tested methods', quality_text='Methods the emulator has, by the worst result on any engine.',
               match='Matching in tests', match_text='One test case run on one engine is one pair.',
               registered='Registered', stub_candidate='Emulator stub', missing='No registration',
               matches='No difference', unclear='Cause not isolated', differs='Differs', untested='No test result',
               full='Full match', extra='Only an extra return value', returned='Different return value', state='Different variable state',
               not_run='Call not run', skipped='Not compared'),
    'pl': dict(title='Postęp emulatora', total='Wszystkie metody', present='W emulatorze', engines='silniki', methods='metody', pairs='pary', snapshot='Stan na',
               coverage='Pokrycie metod', coverage_text='Metody znalezione w oryginalnych silnikach. „Wszystkie metody” obejmują też moduły scen.',
               quality='Przetestowane metody', quality_text='Metody obecne w emulatorze, według najgorszego wyniku na którymkolwiek silniku.',
               match='Zgodność w testach', match_text='Jeden przypadek testowy na jednym silniku to jedna para.',
               registered='Zarejestrowana', stub_candidate='Stub w emulatorze', missing='Brak rejestracji',
               matches='Bez różnicy', unclear='Sprawca nieustalony', differs='Różni się', untested='Bez wyniku testu',
               full='Pełna zgodność', extra='Tylko nadmiarowy zwrot', returned='Inny zwracany wynik', state='Inny stan zmiennych',
               not_run='Wywołanie niewykonane', skipped='Bez porównania'),
}
# Bar segments: key in the counts, label, color, color of the number on it.
COVERAGE = [(s, s, COLORS[s], '#0b1420' if s != 'missing' else '#edf4fc') for s in ('registered', 'stub_candidate', 'missing')]
QUALITY = [('matches', 'matches', OUTLINES['matches'], '#0b1420'), ('unclear', 'unclear', OUTLINES['unclear'], '#0b1420'),
           ('differs', 'differs', OUTLINES['differs'], '#0b1420'), (None, 'untested', NONE, '#edf4fc')]
MATCH = [('match', 'full', '#338ced', '#0b1420'), ('extra', 'extra', '#8fc0f5', '#0b1420'), ('return', 'returned', '#efb75d', '#0b1420'),
         ('state', 'state', '#ff4d5e', '#0b1420'), ('not_run', 'not_run', '#a8323e', '#ffffff'), ('skipped', 'skipped', NONE, '#edf4fc')]


def render_progress(tracker, report, lang, stamp):
    c = COPY[lang]
    # The map also shows the few methods only the emulator has; they cover nothing in the original.
    methods = [m for t in groups(tracker) for m in t['methods'] if m['original']]
    family = {b['id']: b['family'] for b in tracker['binaries']}
    has = lambda m, f: any(family[o['binary_id']] == f for o in m['original'])
    # A reviewed method is a registered one, for this purpose.
    kind = lambda m: m['status'] if m['status'] in ('stub_candidate', 'missing') else 'registered'
    width, left, bar_x = 1200, 40, 270
    bar_width = width - left - bar_x
    number = (lambda n: f'{n:,}') if lang == 'en' else (lambda n: f'{n:,}'.replace(',', '\u00a0') if n >= 10000 else str(n))
    parts, y = [], 64

    def text(x, y, value, size=14, fill='#a9bacd', weight=400, anchor='start'):
        parts.append(f'<text x="{x:g}" y="{y:g}" font-size="{size}" fill="{fill}" font-weight="{weight}" text-anchor="{anchor}">{escape(str(value))}</text>')

    def section(title, note, segments, rows):
        nonlocal y
        y += 46
        text(left, y, title, 22, '#edf4fc', 700)
        text(left, y + 24, note, 14)
        y += 52
        x = left
        for _, label, color, _ in segments:
            parts.append(f'<rect x="{x:g}" y="{y - 11}" width="12" height="12" rx="2" fill="{color}"/>')
            text(x + 19, y, c[label], 14)
            x += 40 + 7.7 * len(c[label])
        y += 18
        for name, detail, counts in rows:
            total = sum(counts.values())
            text(left, y + 14, name, 16, '#edf4fc', 700)
            text(left, y + 31, detail, 12)
            x = bar_x
            for key, label, color, ink in segments:
                share = counts[key] / total if total else 0
                if not share:
                    continue
                w = share * bar_width
                parts.append(f'<g><title>{escape(f"{name}: {c[label]} {number(counts[key])} ({share:.1%})")}</title>'
                             f'<rect x="{x:.1f}" y="{y}" width="{max(w - 2, 1):.1f}" height="32" rx="3" fill="{color}"/>')
                if share >= .035:
                    text(round(x + w / 2 - 1, 1), y + 21, f'{share:.0%}', 14, ink, 700, 'middle')
                parts.append('</g>')
                x += w
            y += 46

    text(left, y, c['title'], 36, '#edf4fc', 700)
    families = report['families']
    coverage = [(c['total'], methods)] + [(f, [m for m in methods if has(m, f)]) for f in families]
    section(c['coverage'], c['coverage_text'], COVERAGE,
            [(name, f"{c['methods']}: {number(len(ms))}", Counter(map(kind, ms))) for name, ms in coverage])
    present = [m for m in methods if m['status'] != 'missing']
    section(c['quality'], c['quality_text'], QUALITY,
            [(c['present'], f"{c['methods']}: {number(len(present))}", Counter(map(test_result, present)))])
    section(c['match'], c['match_text'], MATCH,
            [(f, f"{c['engines']}: {report['engines'][f]}, {c['pairs']}: {number(sum(report['pairs'][f].values()))}",
              Counter(report['pairs'][f])) for f in families])
    text(left, y + 22, f"{c['snapshot']}: {stamp}", 12, '#8297af')
    height = y + 46
    return (f'<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" viewBox="0 0 {width} {height}" role="img" aria-labelledby="title">'
            f'<title id="title">{escape(c["title"])}</title><rect width="100%" height="100%" fill="#0b1420"/>'
            '<g font-family="DejaVu Sans,Arial,sans-serif">' + ''.join(parts) + '</g></svg>\n')
