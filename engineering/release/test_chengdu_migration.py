import copy
import runpy
import unittest
from pathlib import Path

issuer = runpy.run_path(str(Path(__file__).with_name("issue-current-identity-metadata.py")))


class RegistrationTest(unittest.TestCase):
    def setUp(self):
        self.old = {i: dict(releaseId=i, indexGeneration=i+100, releaseVersion=1)
                    for i in (1001, 2002)}
        self.current = copy.deepcopy(self.old)
        self.new = {1000: dict(releaseId=3000, indexGeneration=3100, releaseVersion=1),
                    2002: self.old[2002].copy()}
        self.check = dict(mode="CHENGDU_1000_REPLACEMENT", conflicts=[], counts=[0, 0, 0])

    def validate(self):
        issuer["validate_migration_registration"](self.old, self.current, self.new, self.check)

    def test_missing_or_unrelated_approval(self):
        for approval in ({}, {"status": "ACCEPTED_SOURCE_ONLY"},
                         {"identityMigration": {"from": 1001, "to": 1000,
                                                "baselineSha256": "other", "sourceHash": "source"}}):
            with self.assertRaises(issuer["IssuanceRejected"]):
                issuer["validate_migration_approval"](approval, "baseline", "source")

    def test_only_new_registration(self):
        self.validate()

    def test_reject_drift(self):
        for record, field, value in [(self.current[1001], "releaseId", 999),
                                     (self.new[1000], "indexGeneration", 1101),
                                     (self.new[2002], "releaseVersion", 2),
                                     (self.check, "counts", [0, 1, 0])]:
            prior = record[field]
            record[field] = value
            with self.assertRaises(issuer["IssuanceRejected"]):
                self.validate()
            record[field] = prior


if __name__ == "__main__":
    unittest.main()
