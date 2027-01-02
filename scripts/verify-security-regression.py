"""按整改编号执行测试，并核对本轮 Surefire 实际执行的测试方法。"""

import argparse
import csv
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from xml.etree import ElementTree


ROOT = Path(__file__).resolve().parents[1]
MATRIX = ROOT / "scripts/security-regression.tsv"
MODULES = ":service-admin,:service-merchant,:service-job,:service-openapi,:service-data,:service-payment,:service-clearing,:service-settlement,:service-risk"
REQUIRED = set("""
    U01 U02 U03 U04 U05 U06 U07 U08 U09 U10 U11 U12 U13 U14 U15 U16 U17 U18 U19 U20 U21 U22 U24 U25 U26 U27 U28 U29 U30 U31 U32 U33 U34 U35 U36 U37 U38 U40 U41 U42 U43 U44 U45 U46 U48 U49 U50 U51 U52
    BK-01 BK-02 BK-03 FE-02 LOGIN-MFA OP-MFA
""".split())


def select_tests(matrix, with_docker):
    selected = {}
    issues = {"local": set(), "docker": set()}
    for row in csv.DictReader(matrix, delimiter="\t"):
        issue, profile, suite = row["issue"], row["profile"], row["test_class"]
        methods = row["methods"].split(",")
        if (profile not in issues or issue not in REQUIRED
                or not suite.startswith("com.scott.payment.")
                or not all(part.isidentifier() for part in suite.split(".") + methods)):
            raise ValueError(f"无效回归登记 {issue} {suite}")
        issues[profile].add(issue)
        if with_docker or profile == "local":
            selected.setdefault(suite, set()).update(methods)
    if issues["local"] != REQUIRED or issues["docker"] != {"U03", "U10", "U26", "U46"}:
        raise ValueError("整改编号或独立容器验证项缺失，请核对 security-regression.tsv")
    return selected


def report_versions(root):
    # 同名测试可能位于不同模块。只检查主工程下各模块的报告。
    return {path: path.stat().st_mtime_ns
            for pattern in ("*/target/surefire-reports", "*/*/target/surefire-reports")
            for folder in root.glob(pattern) for path in folder.glob("TEST-*.xml")}


def verify_reports(required, before, after):
    remaining = dict(required)
    count = 0
    for path, version in after.items():
        if before.get(path) == version:
            continue
        suite = path.name[len("TEST-"):-len(".xml")]
        if suite not in required:
            continue
        report = ElementTree.parse(path).getroot()
        cases = report.findall("testcase")
        if report.get("name") != suite or not cases or len(cases) != int(report.get("tests")):
            raise ValueError(f"测试报告不完整 {suite}")
        if any(int(report.get(key)) for key in ("skipped", "failures", "errors")):
            raise ValueError(f"测试有跳过、失败或错误 {suite}")
        # JUnit 参数化测试的名称包含入参类型及用例序号。
        ran = {case.attrib["name"].split("(", 1)[0] for case in cases}
        missing = required[suite] - ran
        if missing:
            raise ValueError(f"{suite} 未执行 {', '.join(sorted(missing))}")
        remaining.pop(suite)
        count += len(cases)
    if remaining:
        raise ValueError(f"缺少本次执行结果 {', '.join(sorted(remaining))}")
    return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--with-docker", action="store_true", help="额外执行 U03、U10、U26、U46 的 Testcontainers 实库测试")
    parser.add_argument("--offline", action="store_true", help="只使用 Maven 本地依赖")
    parser.add_argument("--staged", action="store_true", help="仅检验 Git 暂存区，在临时副本构建")
    args = parser.parse_args()
    if args.staged:
        with TemporaryDirectory(prefix="acquiring-backend-staged-") as snapshot:
            subprocess.run(["git", "checkout-index", "--all", f"--prefix={snapshot}/"], cwd=ROOT, check=True)
            options = [arg for arg in sys.argv[1:] if arg != "--staged"]
            subprocess.run([sys.executable, "-B", "scripts/verify-security-regression.py", *options],
                           cwd=snapshot, check=True)
        return
    with MATRIX.open(encoding="utf-8", newline="") as matrix:
        required = select_tests(matrix, args.with_docker)
    before = report_versions(ROOT)
    command = ["mvn", "-B", "-pl", MODULES, "-am", "-Dsurefire.failIfNoSpecifiedTests=false",
               "-Dtest=" + ",".join(sorted(required)), "test"]
    if args.offline:
        command.insert(1, "-o")
    subprocess.run(command, cwd=ROOT, check=True)
    total = verify_reports(required, before, report_versions(ROOT))
    profile = "含 U03、U10、U26、U46 容器测试" if args.with_docker else "未运行容器测试"
    print(f"回归通过，{len(required)} 个测试类，{total} 项，{profile}")


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        sys.exit(error.returncode)
    except (ValueError, ElementTree.ParseError) as error:
        sys.exit(str(error))
