# SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
# SPDX-License-Identifier: Apache-2.0

"""Run the release compatibility fixture on the existing isolated API 29 runner."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from tempfile import TemporaryDirectory
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent.parent
TASK = ':source:extension-manager:connectedDebugAndroidTest'
CLASS = 'org.tsuyomi.source.extensionmanager.SourcePolicyClientCustodyInstrumentedTest'
METHOD = 'requiredExactReleasePairInstallsOpensAndReadsAllSources'
SCHEMAS = ('hxp-manifest-v1.schema.json', 'hxp-manifest-v2.schema.json', 'source-policy-v1.schema.json')


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def assert_clean_host(revision: str) -> None:
    def git(*args: str) -> str:
        return subprocess.check_output(['git', *args], cwd=ROOT, text=True).strip()

    if not re.fullmatch(r'[0-9a-f]{40}', revision) or git('rev-parse', 'HEAD') != revision:
        raise ValueError('Host revision must be the full checked-out commit SHA')
    if git('--no-optional-locks', 'status', '--porcelain=v1', '--untracked-files=all'):
        raise ValueError('Exact-pair verification requires a clean host checkout')


def require_pass(results: Path) -> dict[str, int]:
    suites = [ET.parse(path).getroot() for path in sorted(results.rglob('TEST-*.xml'))]
    cases = [case for suite in suites for case in suite.iter('testcase')]
    if len(cases) != 1 or cases[0].get('classname') != CLASS or cases[0].get('name') != METHOD:
        raise ValueError('Expected exactly the selected release-pair testcase in fresh instrumentation XML')
    counts = {
        'tests': len(cases),
        'skipped': sum(case.find('skipped') is not None for case in cases),
        'failures': sum(case.find('failure') is not None for case in cases),
        'errors': sum(case.find('error') is not None for case in cases),
    }
    for outcome in ('skipped', 'failures', 'errors'):
        counts[outcome] = max(counts[outcome], sum(int(suite.get(outcome, '0')) for suite in suites))
    if any(counts[key] for key in ('skipped', 'failures', 'errors')):
        raise ValueError(f'Required release-pair instrumentation did not pass: {counts}')
    return counts


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--host-revision')
    parser.add_argument('--bundle-sha256')
    parser.add_argument('--fixture-only', action='store_true', help='Local dirty-tree diagnostic; no release provenance')
    parser.add_argument('--fixtures', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True, help='New JSON result file')
    parser.add_argument('--mode', choices=('high', 'ci'), default='high')
    args = parser.parse_args()
    if args.fixture_only:
        if args.mode != 'high' or args.host_revision or args.bundle_sha256:
            parser.error('--fixture-only is local and accepts no revision or release input digest')
    elif not args.host_revision or not args.bundle_sha256:
        parser.error('Exact-pair mode requires --host-revision and --bundle-sha256')
    try:
        if not args.fixture_only:
            assert_clean_host(args.host_revision)
        if args.output.exists():
            raise ValueError(f'Refusing to overwrite {args.output}')
        fixtures = args.fixtures.resolve(strict=True)
        receipt = (fixtures / 'pair.json').read_bytes()
        receipt_sha256 = hashlib.sha256(receipt).hexdigest()
        pair = json.loads(receipt)
        if args.fixture_only:
            if pair['bundleSha256'] is not None or pair['sourceRevision'] is not None:
                raise ValueError('--fixture-only requires a developer fixture, not a release input')
        else:
            if not re.fullmatch(r'[0-9a-f]{64}', args.bundle_sha256) or pair['bundleSha256'] != args.bundle_sha256:
                raise ValueError('Fixture was not packaged from the required release input digest')
            if not re.fullmatch(r'[0-9a-f]{40}', pair['sourceRevision'] or ''):
                raise ValueError('Fixture does not name an immutable extension commit')
        schemas = {name: sha256(ROOT / 'tsuyomi-protocol' / 'schemas' / name) for name in SCHEMAS}
        if pair['schemas'] != schemas:
            raise ValueError('Producer and selected host HXP / policy schemas differ')
        with TemporaryDirectory(prefix='tsuyomi-release-pair-results-') as results:
            # Windows Python uppercases inherited environment keys in android_api29.py.
            env = os.environ | {
                'EXTENSION_PAIR_ASSETS': str(fixtures),
                'EXTENSION_PAIR_RECEIPT_SHA256': receipt_sha256,
                'EXTENSION_PAIR_RESULTS': results,
            }
            subprocess.run([
                sys.executable, str(ROOT / 'tools' / 'android_api29.py'), '--mode', args.mode,
                '--task', TASK, '--test-class', f'{CLASS}#{METHOD}',
            ], cwd=ROOT, env=env, check=True)
            counts = require_pass(Path(results))
        if not args.fixture_only:
            assert_clean_host(args.host_revision)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        with args.output.open('x', encoding='utf-8') as output:
            json.dump({**pair, 'hostRevision': args.host_revision, 'fixtureReceiptSha256': receipt_sha256,
                       'fixtureOnly': args.fixture_only, 'instrumentation': counts}, output, indent=2, sort_keys=True)
            output.write('\n')
        if args.fixture_only:
            print(f'Local fixture diagnostic passed (no release provenance): {counts}')
        else:
            print(f'Exact pair passed: host {args.host_revision}, extensions {pair["sourceRevision"]}; {counts}')
        return 0
    except (ValueError, KeyError, OSError, ET.ParseError, subprocess.CalledProcessError) as error:
        print(f'Exact pair failed: {error}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
