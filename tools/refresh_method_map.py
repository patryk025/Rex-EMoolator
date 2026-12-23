#!/usr/bin/env python3
"""Refresh the method map and the crosscheck results shown in the documentation.

    gradlew :core:crosscheck
    python tools/refresh_method_map.py --atlas D:/Aidem-Media-DLL-Analysis

Needs the Atlas (Aidem-Media-DLL-Analysis), a separate repository with the DLL snapshots: it
says which methods the original engines have and joins them with the crosscheck report. Writes:

    docs/assets/method-map/data.json        the map (docs/*/reference/method-map.md)
    docs/assets/method-map/crosscheck.json  test results, for the map and docs/*/emulator/divergences.md
    images/method-map{,.pl}.svg             the map in the READMEs, and the numbers in their alt text
    images/progress{,.pl}.svg               percentage bars in the READMEs: coverage and test results

--tracker reuses an existing Atlas export instead of making one. Standard library only.
"""
import argparse
from collections import Counter, defaultdict
from datetime import date
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import tomllib

from render_method_map import groups, reference_link, render, render_docs_data
from render_progress import render_progress

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / 'docs' / 'assets' / 'method-map'
REPORT = ROOT / 'core' / 'build' / 'reports' / 'crosscheck'
CROSSCHECK = ROOT / 'tools' / 'crosscheck'
FAMILIES = ['Piklib 6.1', 'Piklib 7.1', 'Piklib 7.2', 'Piklib 8', 'BlooMoo']
EXAMPLE_ORDER = ['Piklib 8', 'BlooMoo', 'Piklib 7.2', 'Piklib 7.1', 'Piklib 6.1']
DIFFERENT = ('state_differs', 'emulator_failed', 'return_differs')


def load(path):
    return json.loads(Path(path).read_text(encoding='utf-8'))


def export_tracker(atlas, out):
    folder = atlas / 'snapshots'
    snapshots = [str(p) for d in (folder / 'batch', folder) for p in sorted(d.glob('*.snapshot.json'))]
    if not snapshots:
        raise SystemExit(f'no snapshots in {atlas}')
    # A list this long does not fit a Windows command line, so main() gets it directly.
    code = 'import json, sys; from ams.tracker import main; main(json.load(sys.stdin))'
    arguments = snapshots + ['--emulator-root', str(ROOT), '--crosscheck', str(REPORT / 'steps.json'),
                             '--reviews', str(atlas / 'tracker-reviews.json'), '--out', str(out)]
    subprocess.run([sys.executable, '-c', code], input=json.dumps(arguments), text=True, cwd=atlas, check=True,
                   env=dict(os.environ, PYTHONUTF8='1'))


def script_usage(atlas, tracker):
    """(type, method) -> games and places in the scripts that call it, and the number of games."""
    source = atlas / 'data' / 'script-usage.json'
    if not source.is_file():
        return {}, 0
    sys.path.insert(0, str(atlas))
    from ams.roadmap import usage_index
    used, _, counted = usage_index(load(source), {t['name']: t for t in tracker['types']})
    return {(scope, name): use for (scope, kind, name), use in used.items() if kind == 'method'}, counted['titles']


def parse_value(text):
    """'"5" (INTEGER)' -> ['5', 'INTEGER']; nothing -> None."""
    match = re.fullmatch(r'"(.*)" \((.+)\)', text, re.S)
    # An unreadable byte is stored as the replacement character, which says nothing on a page.
    return [match[1].replace('\ufffd', '?'), match[2]] if match else None


class Results:
    def __init__(self, tracker):
        self.steps, summary = load(REPORT / 'steps.json'), load(REPORT / 'summary.json')
        if tracker.get('crosscheck', {}).get('generated') != self.steps['generated']:
            raise SystemExit('the Atlas export was made from another crosscheck report; run it again')
        self.cases = {c['id']: c for c in load(CROSSCHECK / 'engine-results.json')['cases']}
        family = {b['id']: b['family'] for b in tracker['binaries']}
        self.sha = {e: d['sha256'].lower() for e, d in self.steps['engines'].items()}
        self.family = {e: family.get(sha) for e, sha in self.sha.items()}
        self.verdicts = {(v['case'], e): v for v in summary for e in v['engines']}

    def pairs(self):
        """Per family: what went wrong first in each case on each engine."""
        counts = {f: Counter() for f in FAMILIES}
        for verdict in self.steps['verdicts']:
            outcomes = [s['outcome'] for s in verdict['steps']]
            first = next((o for o in outcomes if o in ('state_differs', 'emulator_failed')), None)
            for engine in verdict['engines']:
                v = self.verdicts[verdict['case'], engine]
                kind = ('skipped' if v['outcome'] == 'SKIPPED' else 'not_run' if first == 'emulator_failed'
                        else 'state' if first or v['stateMatched'] < v['stateChecks']
                        else 'match' if v['outcome'] == 'PASS' else 'return' if 'return_differs' in outcomes
                        else 'extra' if v['outcome'] == 'PARTIAL' else 'state')
                counts[self.family[engine]][kind] += 1
        return counts

    def engines(self):
        return Counter(self.family[e] for e in {e for v in self.steps['verdicts'] for e in v['engines']})

    def examples(self, api, binaries):
        """(case, step, family, engine) where only this method ran and the result differed."""
        for verdict in self.steps['verdicts']:
            for step in verdict['steps']:
                if step['api'] == [api] and step['outcome'] in DIFFERENT:
                    for engine in verdict['engines']:
                        if self.sha[engine] in binaries:
                            yield verdict['case'], step['step'], self.family[engine], engine

    def describe(self, case, step, engine):
        call = self.cases[case]['steps'][step]
        lines = self.verdicts[case, engine]['mismatches']
        line = next((m for m in lines if m.startswith(f'after {call}:')), None) or \
            next((m for m in lines if m.startswith(f'{call} returned')), None)
        match = line and re.fullmatch(r'(?:after )?' + re.escape(call) + r'(?:: (\S+) =| returned) (.*), engine (.*)', line, re.S)
        if not match:
            return None
        recorded = next(r for r in self.cases[case]['results'] if engine in r['engines'])
        before = ([recorded['initial']] + [s['state'] for s in recorded['steps']])[step]
        start = before.get(match[1]) if match[1] else None
        return {'call': call, 'family': self.family[engine], 'var': match[1], 'start': start and start[1],
                'original': parse_value(match[3]), 'emulator': parse_value(match[2])}


def crosscheck_data(tracker, usage, games, stamp):
    results = Results(tracker)
    curated = tomllib.loads((CROSSCHECK / 'differences.toml').read_text(encoding='utf-8'))
    notes = {d['method']: d for d in curated['difference']}
    methods, rows, outside, used_notes = {}, [], defaultdict(list), set()
    for t in groups(tracker):
        for m in t['methods']:
            if not m['original'] or m['status'] == 'missing':
                continue
            api, check = f"{t['name']}.{m['name']}", m['crosscheck']
            use = usage.get((t['name'], m['name']), {'titles': 0, 'places': 0})
            methods[api] = {'status': check['status'], 'games': use['titles'], 'places': use['places'],
                            'families': {f: c['status'] for f, c in check['families'].items()}}
            for f, c in check['not_in_original'].items():
                if c['status'] in ('differs', 'return_differs') and f not in check['families']:
                    outside[f].append(api)
            if check['status'] not in ('differs', 'return_differs'):
                continue
            found = sorted(results.examples(api, {o['binary_id'] for o in m['original']}),
                           key=lambda e: EXAMPLE_ORDER.index(e[2]))
            note = notes.get(api)
            chosen = [e for e in found if note and (e[0], e[1], e[2]) == (note['case'], note['step'], note['family'])]
            row = next(filter(None, (results.describe(c, s, e) for c, s, _, e in chosen + found)), None)
            if row is None:
                print(f'warning: no example for {api}', file=sys.stderr)
                row = {}
            row.update(method=api, ref=reference_link(t['name']), group=note['group'] if note else 'other')
            if chosen:
                used_notes.add(api)
                row.update(pl=note['pl'], en=note['en'])
            else:
                print(f'warning: {api} needs a description in tools/crosscheck/differences.toml', file=sys.stderr)
            rows.append(row)
    for api in sorted(set(notes) - used_notes - {r['method'] for r in rows}):
        print(f'note: {api} no longer differs; its entry in differences.toml can go', file=sys.stderr)
    return {'date': stamp, 'families': FAMILIES, 'engines': results.engines(), 'cases': len(results.cases), 'games': games,
            'pairs': results.pairs(), 'groups': curated['group'], 'rows': rows, 'methods': methods, 'outside': outside}


def update_readme(path, tracker, stamp):
    """The numbers in the alt text of the map: "61 groups and 1047 type/method pairs, as of DATE"."""
    types = groups(tracker)
    count = sum(len(t['methods']) for t in types)
    text = path.read_bytes().decode('utf-8')
    text, changed = re.subn(r'(\[!\[[^\]]*?: )\d+( \w+ (?:and|i) )\d+([^\]]*?)\d{4}-\d\d-\d\d(\])',
                            rf'\g<1>{len(types)}\g<2>{count}\g<3>{stamp}\g<4>', text)
    if changed != 1:
        raise SystemExit(f'{path.name}: the alt text of the method map was not found')
    path.write_bytes(text.encode('utf-8'))


def write(path, text):
    path.write_text(text, encoding='utf-8', newline='\n')
    print('wrote', path.relative_to(ROOT).as_posix())


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--atlas', type=Path, required=True, help='the Aidem-Media-DLL-Analysis repository')
    parser.add_argument('--tracker', type=Path, help='an existing export of ams.tracker')
    parser.add_argument('--date', default=date.today().isoformat())
    args = parser.parse_args()
    if not (REPORT / 'steps.json').is_file():
        raise SystemExit('no crosscheck report; run gradlew :core:crosscheck first')
    with tempfile.TemporaryDirectory() as temp:
        export = args.tracker or Path(temp) / 'tracker.json'
        if not args.tracker:
            export_tracker(args.atlas.resolve(), export)
        tracker = load(export)
    usage, games = script_usage(args.atlas.resolve(), tracker)
    report = crosscheck_data(tracker, usage, games, args.date)
    write(ASSETS / 'data.json', render_docs_data(tracker, args.date))
    write(ASSETS / 'crosscheck.json', json.dumps(report, ensure_ascii=False, separators=(',', ':')) + '\n')
    for lang, suffix, readme in (('en', '', 'README.md'), ('pl', '.pl', 'README.pl.md')):
        write(ROOT / 'images' / f'method-map{suffix}.svg', render(tracker, lang, args.date))
        write(ROOT / 'images' / f'progress{suffix}.svg', render_progress(tracker, report, lang, args.date))
        update_readme(ROOT / readme, tracker, args.date)


if __name__ == '__main__':
    main()
