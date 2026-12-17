#!/usr/bin/env python3
"""Read-only identity migration preflight. Never issues or activates a release."""
import argparse
import hashlib
import json
from pathlib import Path
import sys


def rows(document):
    value = document.get("rows", document.get("plays"))
    if not isinstance(value, list) or len(value) != 32:
        raise ValueError("CURRENT32_COUNT")
    indexed = {row["gameId"]: row for row in value}
    if len(indexed) != 32:
        raise ValueError("CURRENT32_DUPLICATE")
    return indexed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path, help="Exact signed runtime manifest in the running classpath")
    parser.add_argument("candidate", type=Path, help="Unsigned candidate identity rows")
    parser.add_argument("--expect-baseline-sha256", required=True,
                        help="SHA-256 of the exact signed runtime manifest observed in the live classpath")
    arguments = parser.parse_args()
    baseline_bytes = arguments.baseline.read_bytes()
    if hashlib.sha256(baseline_bytes).hexdigest() != arguments.expect_baseline_sha256:
        raise ValueError("BASELINE_SHA_MISMATCH")
    candidate_bytes = arguments.candidate.read_bytes()
    baseline = json.loads(baseline_bytes)
    candidate = json.loads(candidate_bytes)
    if baseline.get("manifestKind") != "runtime-metadata-canonical" or baseline.get("manifestStatus") != "SIGNED_CANONICAL_INPUT" or baseline.get("consumable") is not True:
        raise ValueError("BASELINE_NOT_SIGNED")
    if candidate.get("consumable") is True or candidate.get("manifestStatus") == "SIGNED_CANONICAL_INPUT":
        raise ValueError("CANDIDATE_MUST_BE_UNSIGNED")
    old, new = rows(baseline), rows(candidate)
    if set(new) != (set(old) - {1001}) | {1000}:
        raise ValueError("IDENTITY_MEMBERSHIP_DRIFT")
    for game_id in set(old) - {1001}:
        if new[game_id] != old[game_id]:
            raise ValueError(f"OTHER_GAME_CHANGED:{game_id}")
    before, after = old[1001], new[1000]
    if (before.get("gameCode"), before.get("playVersion"), before.get("regionCode")) != ("chengdu1001", "chengdu1001-v1.0.0", "CN-51-01"):
        raise ValueError("OLD_IDENTITY_MISMATCH")
    if (after.get("gameCode"), after.get("playVersion"), after.get("regionCode"), after.get("family")) != ("mahjong1000", "mahjong1000-v1.0.0", "CN-51-01", "mahjong:xue-zhan"):
        raise ValueError("NEW_IDENTITY_MISMATCH")
    if after.get("releaseId") or after.get("indexGeneration") or after.get("sourceHash"):
        raise ValueError("CANDIDATE_CANNOT_ASSIGN_ISSUED_VALUES")
    if (after.get("snapshotSchemaVersion"), after.get("cardCodecVersion"),
            after.get("eventInterpreterVersion"), after.get("protocolVersion"),
            after.get("contractVersion")) != (before.get("snapshotSchemaVersion"),
            before.get("cardCodecVersion"), before.get("eventInterpreterVersion"),
            before.get("protocolVersion"), before.get("contractVersion")):
        raise ValueError("ROOM_CONTRACT_DRIFT")
    print(json.dumps({"status": "UNSIGNED_IDENTITY_SCOPE_VALID", "activationAllowed": False,
                      "baselineSha256": hashlib.sha256(baseline_bytes).hexdigest(),
                      "candidateSha256": hashlib.sha256(candidate_bytes).hexdigest(),
                      "changedGameIds": [1001, 1000]}, sort_keys=True))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError) as error:
        print(f"REJECTED:{error}", file=sys.stderr)
        sys.exit(2)
