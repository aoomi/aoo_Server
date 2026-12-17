"""Read-only tests for the fixed local Chengdu issue."""
import pwd
import os
import json
from pathlib import Path
import runpy
import unittest


class LocalXmlIssueTest(unittest.TestCase):
    def setUp(self):
        self.api = runpy.run_path(str(Path(__file__).with_name("issue-chengdu-xml.py")))

    def test_reproduce_only_one_replacement(self):
        manifest,registry,row,client,request,compiled=self.api["reviewed_inputs"]()
        self.assertEqual(row["sourceHash"],compiled["candidate"]["sourceHash"])
        self.assertEqual(row["releaseId"],client["releaseId"])
        self.assertFalse(manifest["consumable"])
        self.assertFalse(registry["consumable"])

    def test_reproducible_source(self):
        files, claim, _ = self.api["render"]()
        self.assertEqual(files,self.api["render"]()[0])
        doc=json.loads(files[self.api["MANIFEST"]])
        self.assertEqual(doc["releaseIssuer"],"issue-chengdu-xml.py")
        self.assertEqual(doc["authority"]["localOperator"],pwd.getpwuid(os.getuid()).pw_name)
        self.assertNotIn("approver",doc["authority"])
        self.assertEqual(claim["registrySha256"],self.api["sha"](files[self.api["REGISTRY"]]))

    def test_reject_other_change(self):
        new = self.api["reviewed_inputs"]()[0]
        old = json.loads(self.api["BASE"].read_bytes())
        next(r for r in new["rows"] if r["gameId"] != 1000)["playVersion"] = "drift"
        with self.assertRaisesRegex(ValueError,"OTHER_GAME_DRIFT"):
            self.api["replacement"](new, old)

    def test_reject_escaped_rehearsal_literals(self):
        candidate = self.api["reviewed_inputs"]()[-1]["candidate"]
        values = self.api["snapshots"](candidate)
        def wire(rows):
            return "\t".join(json.dumps(row, indent=1).encode().hex() for row in rows)
        self.api["verify_persisted"](wire(values), candidate)
        for index, field, value in [(0,"releaseId",910000000001), (1,"indexGeneration",91000001)]:
            stale = list(values)
            stale[index] = {**values[index],field:value}
            with self.assertRaisesRegex(ValueError,"SNAPSHOT_DRIFT"):
                self.api["verify_persisted"](wire(stale),candidate)

    def test_reject_unapproved_digest(self):
        claim=dict(edition="invalid",registrySha256="invalid",manifestSha256="invalid")
        for key in ("manifestSha256","registrySha256","edition"):
            with self.assertRaisesRegex(ValueError,"INDEPENDENT_PAIR_APPROVAL_REQUIRED"):
                self.api["require_pin"]({**claim,key:"mismatch"})


if __name__ == "__main__":
    unittest.main()
