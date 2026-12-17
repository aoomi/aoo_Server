#!/usr/bin/env python3
"""Read-only initial shared-5100 issuer request. Never signs or activates."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

MASTER = "chessRule_5100_mahjong.xml"
ALLGAME = "chessGame_1_allgame.xml"
RULE, FALLBACK = "51001003", "51001001"
PREDECESSOR = "d96312208aec77f30eea336213729529807ca4cfa959c4fd8f12745f071069b7"
IDENTITY = ("gameId", "gameCode", "family", "playVersion", "regionCode")
FIELDS = {*IDENTITY, "sourceHash"}
PROBE = b"AOO_5100_XML_PROBE="
SHA = re.compile(r"[0-9a-f]{64}")
LIMIT = 2 * 1024 * 1024

class ScopeError(ValueError):
    pass

def need(ok, code):
    if not ok:
        raise ScopeError(code)

def sha(raw):
    return hashlib.sha256(raw).hexdigest()

def read(path):
    need(path.is_file() and not path.is_symlink() and path.stat().st_size <= LIMIT, "BAD_INPUT_FILE")
    return path.read_bytes()

def xml(raw):
    need(not re.search(rb"<!\s*(?:DOCTYPE|ENTITY)\b", raw, re.I), "XML_DECLARATIONS_NOT_ALLOWED")
    root = ET.fromstring(raw)
    need(root.tag == "objects" and all(node.tag == "sample" for node in root), "XML_SAMPLES_REQUIRED")
    return [row.attrib for row in root]

def unique_rows(rows):
    need(isinstance(rows, list) and all(isinstance(r, dict) and
        type(r.get("gameId")) is int and r["gameId"] > 0 for r in rows), "INVALID_GAME_ROWS")
    result = {r["gameId"]:r for r in rows}
    need(len(rows) == len(result), "DUPLICATE_GAME_ID")
    return result

def same_identity(left,right):
    return all(left.get(k) == right.get(k) for k in IDENTITY)

def fixture_report(path):
    raw = read(path)
    lines = [line[len(PROBE):] for line in raw.splitlines() if line.startswith(PROBE)]
    need(len(lines) == 1, "NATIVE_XML_PROBE_MISSING_OR_AMBIGUOUS")
    values = unique_rows(json.loads(lines[0]))
    need(all(set(row) == FIELDS and SHA.fullmatch(row["sourceHash"]) for row in values.values()), "NATIVE_XML_PROBE_SHAPE")
    return values, sha(raw)

def read_xml_dir(root):
    paths = sorted(root.glob("*.xml"))
    need(paths and root.is_dir() and not root.is_symlink(), "XML_ROOT_REQUIRED")
    return {p.name:read(p) for p in paths}

def one(rows, sid, code):
    matches = [r for r in rows if r.get("sid") == sid and r.get("key") == sid]
    need(len(matches) == 1, code)
    return matches[0]

def derive(baseline, old_xml, new_xml, hall, gateway):
    blob = read(baseline)
    need(sha(blob) == PREDECESSOR, "UNATTESTED_PREDECESSOR")
    manifest = json.loads(blob)
    need(manifest.get("manifestStatus") == "SIGNED_CANONICAL_INPUT"
        and manifest.get("consumable") is True and manifest.get("localMirrorOnly") is not True
        and manifest.get("manifestKind") == "runtime-metadata-canonical", "PREDECESSOR_NOT_SIGNED")
    signed = unique_rows(manifest["rows"])
    need(len(signed) == 32, "CANONICAL_ROSTER_DRIFT")
    old, new = read_xml_dir(old_xml), read_xml_dir(new_xml)
    need(set(old) == set(new) and set((MASTER,ALLGAME)) <= set(old), "CONFIG_FILE_SET_CHANGED")
    need([k for k in old if old[k] != new[k]] == [MASTER], "UNRELATED_XML_CHANGED")
    stock = one(xml(old[MASTER]),RULE,"DINGQUE_RULE_NOT_UNIQUE")
    no_dingque = one(xml(old[MASTER]),FALLBACK,"NO_DINGQUE_RULE_NOT_UNIQUE")
    need(stock.get("runtimeType") == no_dingque.get("runtimeType") == "1"
        and stock.get("array") == "2" and no_dingque.get("array") == "0", "DINGQUE_RULE_SEMANTIC_DRIFT")
    # Exact bytes: one addition on the original SID row, no other XML, price or label change.
    rx = re.compile(rb'(<sample(?=\s)[^<>]*?\bsid="51001003"[^<>]*?)(\s*/>)')
    expected, count = rx.subn(rb'\1 requiresDeckSuitCount="3" onInsufficientSuitsRuleId="51001001"\2',old[MASTER])
    need(count == 1 and expected == new[MASTER], "SHARED_RULE_DELTA_NOT_APPROVED")
    one(xml(new[MASTER]),RULE,"CANDIDATE_DINGQUE_RULE_NOT_UNIQUE")
    source = {}
    consumers = set()
    for row in xml(old[ALLGAME]):
        if row.get("isActive") != "1":
            continue
        gid = int(row["gameId"])
        ident = {"gameId":gid,"gameCode":row["gameCode"],"family":row["familyCode"],
                 "playVersion":row["playVersion"],"regionCode":row["classificationRegionCode"]}
        need(gid not in source and gid in signed and same_identity(ident,signed[gid]), "CANDIDATE_CANNOT_ADMIT_DRAFT_GAME")
        s = signed[gid]
        need((int(row["releaseId"]),int(row["indexGeneration"])) ==
            (s["releaseId"],s["indexGeneration"]), "PREDECESSOR_XML_LOCK_MISMATCH")
        source[gid] = ident
        if row["categoryCode"] != "MAHJONG":
            continue
        area_candidates = [name for name in old if name.startswith("chessAreaRule_"+row["ruleTable"]+"_")]
        need(len(area_candidates) == 1, "PUBLISHED_AREA_XML_AMBIGUOUS")
        if any(RULE in group.get("rule","").split("|") for group in xml(old[area_candidates[0]])):
            consumers.add(gid)
    need(consumers, "NO_PUBLISHED_MAHJONG_CONSUMER")
    h0,hA = fixture_report(hall[0]);h1,hB = fixture_report(hall[1])
    g0,gA = fixture_report(gateway[0]);g1,gB = fixture_report(gateway[1])
    need(h0 == g0 and h1 == g1, "HALL_AND_GATEWAY_XML_PROBES_DISAGREE")
    need(h0.keys() == h1.keys() == source.keys(), "NATIVE_PROBE_SCOPE_MISMATCH")
    changes=[]
    for gid, identity in source.items():
        before, after, registered = h0[gid], h1[gid], signed[gid]
        need(same_identity(identity,before) and same_identity(identity,after) and
            before["sourceHash"] == registered["sourceHash"], "NATIVE_PREDECESSOR_SOURCE_OR_IDENTITY_DRIFT")
        needed = gid in consumers
        need((before["sourceHash"] != after["sourceHash"]) == needed, "UNEXPECTED_SEMANTIC_SOURCE_DELTA")
        if needed:
            changes.append({"identity":identity,"oldSourceHash":before["sourceHash"],"newSourceHash":after["sourceHash"],
                "oldReleaseId":registered["releaseId"],"oldIndexGeneration":registered["indexGeneration"]})
    untouched = sorted(signed.keys() - consumers)
    return {"kind":"AOO_SHARED_5100_ISSUER_REQUEST_V1", "status":"UNSIGNED_PREPARATION",
        "purpose":"LOCAL_SHARED_MAHJONG_5100_NEW_ROOMS_ONLY", "consumable":False, "activationAllowed":False,
        "predecessor":{"sha256":PREDECESSOR,"edition":manifest["releaseEdition"],"historicalReferenceOnly":True},
        "scope":{"sharedRuleId":int(RULE),"minimumDeckSuits":3,"fallbackRuleId":int(FALLBACK),
            "effectiveConsumerIds":sorted(consumers),"unchangedIdentityIds":untouched,
            "noIdentityChange":True,"oldRoomLocksPreserved":True},
        "ruleSourceDigests":{k:{"old":sha(old[k]),"new":sha(new[k])} for k in old},
        "runtimeSourceDigests":sorted(changes,key=lambda x:x["identity"]["gameId"]),
        "probeEvidence":{"hallOld":hA,"hallNew":hB,"gatewayOld":gA,"gatewayNew":gB},
        "issuerToSupply":["authorized-scoped-xml-issuer-and-accepted-exact-request",
            "register-distinct-releaseId-releaseVersion-indexGeneration-for-derived-consumers-only",
            "issuer-verified-live-collision-receipt-and-unexpired-issuance-lease",
            "issuer-attested-exact-manifest-digest-consumed-by-Hall-Gateway-and-Client",
            "retained-old-and-new-lock-recovery-proof-and-safe-new-room-cutover"]}

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--predecessor",required=True,type=Path)
    parser.add_argument("--old-xml",required=True,type=Path)
    parser.add_argument("--new-xml",required=True,type=Path)
    for key in ("hall-probes","gateway-probes"):
        parser.add_argument("--"+key,required=True,type=Path,nargs=2,metavar=("OLD","NEW"))
    a=parser.parse_args()
    # The only output is stdout. Wrapper decides a staging path; no signer/SQL/in-place write.
    print(json.dumps(derive(a.predecessor,a.old_xml,a.new_xml,a.hall_probes,a.gateway_probes),
                     sort_keys=True,ensure_ascii=False,indent=2))

if __name__ == "__main__":
    try:
        main()
    except (ScopeError,KeyError,OSError,ValueError,TypeError,ET.ParseError) as error:
        print(json.dumps({"ok":False,"error":str(error) if isinstance(error,ScopeError) else type(error).__name__}),
              file=sys.stderr)
        sys.exit(2)
