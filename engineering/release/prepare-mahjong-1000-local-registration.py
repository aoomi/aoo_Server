#!/usr/bin/env python3
"""Prepare an unexecuted local STAGED registration transaction from reviewed inputs."""
import argparse
import hashlib
import json
import re
from pathlib import Path

EXPECTED_REHEARSAL_SHA = "a946e193cc3874eebb3726e3536ba8035b9e16cc4b87f48d63822f6c012e86eb"
EXPECTED_PROPOSAL_SHA = "01d61646c735fde39c09bb4657da420bb75457d308da725581b791da687005d8"
DATABASE = "aoo_login_local_xml_20261210"


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def substitute_once(text, old, new):
    if text.count(old) != 1:
        raise ValueError(f"expected one occurrence of {old[:48]!r}, got {text.count(old)}")
    return text.replace(old, new)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    arguments = parser.parse_args()
    work = arguments.root / "work/scratch/mahjong1000-identity-issuance-prep"
    proposal_path = work / "registration-proposal.json"
    rehearsal_path = work / "xml-1000-REHEARSAL.sql"
    review_path = work / "production-compile/review.json"
    compiled_path = work / "production-compile/compiled.json"
    if digest(proposal_path) != EXPECTED_PROPOSAL_SHA or digest(rehearsal_path) != EXPECTED_REHEARSAL_SHA:
        raise ValueError("reviewed input changed")
    proposal = json.loads(proposal_path.read_text())
    review = json.loads(review_path.read_text())
    if review["proposalSha256"] != EXPECTED_PROPOSAL_SHA or review["compiledSha256"] != digest(compiled_path):
        raise ValueError("compile binding changed")
    if proposal["status"] != "PROPOSED_NOT_REGISTERED" or proposal["activationAllowed"] is not False:
        raise ValueError("proposal is not an unsigned registration request")
    if proposal["proposed"] != {"releaseId": 1002026121701,
                                "indexGeneration": 2026121701, "releaseVersion": 2026121701}:
        raise ValueError("proposal literals changed")
    if proposal["proposedSourceHash"] != review["sourceHash"]:
        raise ValueError("source hash mismatch")
    candidate = json.loads(compiled_path.read_text())["candidate"]
    if candidate["sourceHash"] != proposal["proposedSourceHash"]:
        raise ValueError("compiled candidate source mismatch")
    sql = rehearsal_path.read_text()
    sql = sql.replace("910000000001", "1002026121701").replace("91000001", "2026121701")
    sql = sql.replace("@review_actor", "@publication_actor")
    sql = sql.replace("-- The session must set @publication_actor to its actual numeric operator ID.\n", "")
    snapshots = (candidate["catalog"], candidate["configuration"]["rules"],
                 candidate["configuration"]["ui"], [])
    encoded = re.findall(r"CONVERT\(0x([0-9a-f]+) USING utf8mb4\)", sql)
    if len(encoded) != 4:
        raise ValueError("expected four rehearsal snapshots")
    for old_hex, snapshot in zip(encoded, snapshots):
        old_raw = bytes.fromhex(old_hex)
        old_hash = hashlib.sha256(old_raw).hexdigest()
        new_raw = json.dumps(snapshot, ensure_ascii=False, sort_keys=True,
                             separators=(",", ":")).encode("utf-8")
        new_hash = hashlib.sha256(new_raw).hexdigest()
        if sql.count("'" + old_hash + "'") != 1:
            raise ValueError("rehearsal snapshot hash mismatch")
        sql = substitute_once(sql, "CONVERT(0x" + old_hex + " USING utf8mb4)",
                              "CONVERT(0x" + new_raw.hex() + " USING utf8mb4)")
        sql = substitute_once(sql, "'" + old_hash + "'", "'" + new_hash + "'")
    sql = sql.replace("aoo_isolated_chengdu1000", DATABASE)
    sql = substitute_once(sql, "'XML migration rehearsal'", "CONCAT('LOCAL_1000_REGISTRATION proposal="
                          + EXPECTED_PROPOSAL_SHA + " txn=',@registration_txn)")
    sql = substitute_once(sql, "SET @inserted_release=ROW_COUNT();", "SET @inserted_release=ROW_COUNT();")
    sql = substitute_once(sql, "INSERT INTO aoo_compiled_room_create_index",
                          "SET @inserted_region=ROW_COUNT();\nINSERT INTO aoo_compiled_room_create_index")
    sql = substitute_once(sql, "SELECT @inserted_release, ROW_COUNT() AS staged_index_count;\nROLLBACK;",
                          "SET @inserted_index=ROW_COUNT();\n"
                          "INSERT INTO aoo_registration_assert(n) VALUES "
                          "(@inserted_catalog),(@inserted_version),(@inserted_release),"
                          "(@inserted_region),(@inserted_index);\nCOMMIT;\n"
                          "SELECT @registration_txn AS transactionId;\n")
    sql = sql.replace("START TRANSACTION;", "SET time_zone='+00:00';\nSET @publication_actor=1;\nSET @registration_txn=UUID();\n"
                      "CREATE TEMPORARY TABLE aoo_registration_assert(n INT NOT NULL CHECK(n=1));\n"
                      "START TRANSACTION;", 1)
    arguments.output.write_text("-- Mac local STAGED registration only. No signing or activation.\n"
                                "-- created_by=1 follows the existing bootstrap system publication convention, not a human operator.\n"
                                + sql)
    print(json.dumps({"status": "UNEXECUTED_STAGED_REGISTRATION", "outputSha256": digest(arguments.output),
                      "proposalSha256": EXPECTED_PROPOSAL_SHA}, sort_keys=True))


if __name__ == "__main__":
    main()
