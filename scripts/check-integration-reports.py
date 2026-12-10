from pathlib import Path
import xml.etree.ElementTree as ET


REQUIRED_SUITES = {
    ("catalog-service", "CatalogServiceIntegrationTest"),
    ("identity-service", "IdentityServiceIntegrationTest"),
    ("inventory-service", "InventoryReservationServiceIntegrationTest"),
    ("order-service", "OrderServiceIntegrationTest"),
}


def main():
    repo = Path(__file__).resolve().parents[1]
    found = set()
    problems = []
    total = 0

    for report in sorted(repo.glob("*/*/target/failsafe-reports/TEST-*.xml")):
        suite = ET.parse(report).getroot()
        module = report.parents[2].name
        name = suite.attrib["name"].rsplit(".", 1)[-1]
        found.add((module, name))
        tests = int(suite.attrib["tests"])
        skipped = int(suite.attrib["skipped"])
        failures = int(suite.attrib["failures"])
        errors = int(suite.attrib["errors"])
        total += tests
        if tests == 0 or skipped or failures or errors:
            problems.append(
                f"{module}/{name} reported {tests} tests, {skipped} skipped, "
                f"{failures} failures, and {errors} errors."
            )

    for module, name in sorted(REQUIRED_SUITES - found):
        problems.append(f"Missing integration test report for {module}/{name}.")

    if problems:
        raise SystemExit("\n".join(problems))

    print(f"Verified {total} integration tests across {len(found)} suites with zero skips.")


if __name__ == "__main__":
    main()
