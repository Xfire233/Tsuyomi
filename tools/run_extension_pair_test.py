# SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
# SPDX-License-Identifier: Apache-2.0

import tempfile
import unittest
from pathlib import Path

from tools.run_extension_pair import CLASS, METHOD, require_pass


class RequiredPairResultTest(unittest.TestCase):
    def test_requires_the_exact_unskipped_test(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            results = Path(directory)
            report = results / 'TEST-device.xml'
            case = f'<testcase classname="{CLASS}" name="{METHOD}"'
            with self.assertRaisesRegex(ValueError, 'Expected exactly'):
                require_pass(results)
            report.write_text(f'<testsuite>{case}/></testsuite>', encoding='utf-8')
            self.assertEqual(require_pass(results), {'tests': 1, 'skipped': 0, 'failures': 0, 'errors': 0})
            for outcome in ('skipped', 'failure', 'error'):
                with self.subTest(outcome=outcome):
                    report.write_text(f'<testsuite>{case}><{outcome}/></testcase></testsuite>', encoding='utf-8')
                    with self.assertRaisesRegex(ValueError, 'did not pass'):
                        require_pass(results)
            for body in ('', f'{case}/>{case}/>', f'<testcase classname="{CLASS}" name="unrelated"/>'):
                with self.subTest(body=body):
                    report.write_text(f'<testsuite>{body}</testsuite>', encoding='utf-8')
                    with self.assertRaisesRegex(ValueError, 'Expected exactly'):
                        require_pass(results)


if __name__ == '__main__':
    unittest.main()
