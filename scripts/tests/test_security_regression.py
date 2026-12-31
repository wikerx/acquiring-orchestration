"""回归入口自身的反例，防止复用旧报告、跳过和删除用例后误报通过。"""

from io import StringIO
from pathlib import Path
import runpy
from tempfile import TemporaryDirectory
import unittest


CHECK = runpy.run_path(str(Path(__file__).resolve().parents[1] / "verify-security-regression.py"))
VERIFY = CHECK["verify_reports"]


class SecurityRegressionTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.report = Path(directory.name) / "TEST-Example.xml"
        self.required = {"Example": {"checkScope"}}
        self.write_report()

    def write_report(self, skipped=0):
        self.report.write_text(
            f'<testsuite name="Example" tests="1" skipped="{skipped}" failures="0" errors="0">'
            '<testcase name="checkScope(boolean)[1]"/></testsuite>', encoding="utf-8")

    def test_accepts_fresh_parameterized_case(self):
        self.assertEqual(1, VERIFY(self.required, {}, {self.report: 2}))

    def test_rejects_old_result(self):
        with self.assertRaisesRegex(ValueError, "缺少"):
            VERIFY(self.required, {self.report: 1}, {self.report: 1})

    def test_rejects_renamed_method_even_if_suite_passes(self):
        with self.assertRaisesRegex(ValueError, "未执行"):
            VERIFY({"Example": {"otherCase"}}, {}, {self.report: 1})

    def test_rejects_skipped_case(self):
        self.write_report(skipped=1)
        with self.assertRaisesRegex(ValueError, "跳过"):
            VERIFY(self.required, {}, {self.report: 1})

    def test_rejects_incomplete_registry(self):
        matrix = CHECK["MATRIX"].read_text(encoding="utf-8")
        incomplete = "\n".join(row for row in matrix.splitlines() if not row.startswith("U33\t"))
        with self.assertRaisesRegex(ValueError, "缺失"):
            CHECK["select_tests"](StringIO(incomplete), False)

    def test_container_tests_are_explicit(self):
        matrix = CHECK["MATRIX"].read_text(encoding="utf-8")
        local = CHECK["select_tests"](StringIO(matrix), False)
        complete = CHECK["select_tests"](StringIO(matrix), True)
        self.assertEqual({"MerchantKeyMigrationMysqlTests", "MerchantKeyCryptoUsageTests",
                          "MerchantOpenApiIsoDictionaryTests", "ManualFundLockMysqlTests",
                          "ShardingSphereMysql84CompatibilityPocTest"},
                         {name.split(".")[-1] for name in complete.keys() - local.keys()})
