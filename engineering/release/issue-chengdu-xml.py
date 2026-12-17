"""Single-edition local XML issue. Preview exposes digests only; issue requires independent pins and DB proof."""
import argparse
import hashlib
import os
import pwd
import json
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[3]
WORK = ROOT/"work/scratch/mahjong1000-identity-issuance-prep"
BUILD = WORK/"production-compile"
CHECK = ROOT/"Client/scripts/generate-canonical-runtime-metadata-bindings.mjs"
BASE = ROOT/"Server/release-input/runtime-metadata-chengdu-xml-joint-20261210.json"
PRIOR = ROOT/"Server/release-input/identity/canonical-identity-runtime-registry-r32-test-20261127-v4.json"
MANIFEST = "runtime-metadata-canonical-manifest.json"
REGISTRY = "canonical-identity-runtime-registry.json"
DATABASE = "aoo_login_local_xml_20261210"


def require(ok, message):
    if not ok:
        raise ValueError(message)


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def encode(obj):
    return json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()


def load(path, digest):
    raw = path.read_bytes()
    require(sha(raw) == digest, "SOURCE_DRIFT:" + path.name)
    return json.loads(raw)


def replacement(document, baseline):
    rows = {r["gameId"]:r for r in document["rows"]}
    previous = {r["gameId"]:r for r in baseline["rows"]}
    require(len(rows)==len(document["rows"])==len(previous)==32 and
            rows.keys()-previous.keys()=={1000} and previous.keys()-rows.keys()=={1001}, "MEMBERSHIP")
    require(all(encode(rows[k]) == encode(previous[k]) for k in rows.keys() & previous.keys()), "OTHER_GAME_DRIFT")
    return rows[1000]


def reviewed_inputs():
    # Status is part of the bytes reviewed by digest. No signed output is
    # persisted or installed until the independent pin and DB checks succeed.
    request = load(WORK/"registration-proposal.json","01d61646c735fde39c09bb4657da420bb75457d308da725581b791da687005d8")
    previous = load(BASE,request["baselineSha256"])
    prior = load(PRIOR,"a44c877283216c5d3ea28f0254e0d26cf95cb43f84b68ceee5a0833b33cbb446")
    manifest = load(BUILD/"registration-review-UNSIGNED.json","2d8d61b3b429e60599f7f2848baa05612c86118ec94e1a97cd408673a93e8d98")
    registry = load(WORK/"registry-proposal-UNSIGNED.json","69ca8a6ffe5554ad2ee98dd2496bdba8bbc8579b27385cec17e1db54babb08e0")
    compilation = load(BUILD/"compiled.json",registry["compilationSha256"])
    revision = load(WORK/"provider-revision-2/review.json",
        "9cbf9fe3b1a44e47a1f1773910e322cef06064bf7f60c531b257a56c742a087a")
    require(revision["priorArtifactSha256"]==request["candidateArtifactSha256"]
            and revision["registrationSha256"]==manifest["issuanceEvidence"]["proposalSha256"]
            and sha((WORK/"issued-1000"/MANIFEST).read_bytes())==revision["supersedesUnactivatedManifestSha256"]
            and sha((ROOT/revision["artifact"]).read_bytes())==revision["artifactSha256"],"PROVIDER_REVISION_DRIFT")
    require(json.loads((WORK/"provider-revision-2/compile/compiled.json").read_bytes())==compilation,
            "PROVIDER_RECOMPILE_DRIFT")
    request.update(candidateArtifact=revision["artifact"],candidateArtifactSha256=revision["artifactSha256"])
    manifest["releaseEdition"]="chengdu-xml-1000-local-20261217-r2"
    manifest["issuanceEvidence"].update(providerRevision=revision,candidateArtifactSha256=revision["artifactSha256"])
    for path, digest in manifest["sourceDigests"].items():
        require(sha((BUILD/"xml"/Path(path).name).read_bytes())==digest, "XML_DRIFT")
    row = replacement(manifest, previous)
    client = replacement(registry, prior)
    require(all(client[k]==row[k] for k in client.keys() & row.keys()) and
            client["clientRuntimeEntry"]=="chengdu1001" and client["providerKey"]=="native-mahjong-family", "PAIR_DRIFT")
    require(row["sourceHash"] == compilation["candidate"]["sourceHash"] == request["proposedSourceHash"]
            and all(row[k]==request["proposed"][k] for k in ("releaseId","indexGeneration")), "COMPILATION_DRIFT")
    return manifest,registry,row,client,request,compilation


def render():
    manifest,registry,row,client,request,compilation=reviewed_inputs()
    issuer=Path(__file__).name
    edition = manifest["releaseEdition"]
    scope = "MAC_LOCAL_CHENGDU_1000"
    manifest.update(manifestStatus="SIGNED_CANONICAL_INPUT", consumable=True, releaseIssuer=issuer,
                    manifestVersion=edition, sourceContract=dict(releaseIssuer=issuer,releaseEdition=edition))
    manifest.pop("activationAllowed")
    manifest["authority"].update(kind="user-authorized-live-server-xml-publication",scope=scope,
        localOperator=pwd.getpwuid(os.getuid()).pw_name,
        approvalSource="Explicit project owner authorization in the current AOO local migration task",
        database=DATABASE, configurationRoot="config/xml")
    manifest["issuanceEvidence"]["compilationSha256"] = registry["compilationSha256"]
    row["providerBinding"]["implementationEvidence"]=[request["candidateArtifact"]+"#sha256="+request["candidateArtifactSha256"]]
    row.update(artifactVersion=request["candidateArtifactSha256"],issuanceReason="Local Chengdu XML migration")
    registry.update(registryStatus="SIGNED_CANONICAL_INPUT",consumable=True,releaseEdition=edition)
    for key in ("activationAllowed","testOnly"):
        registry.pop(key,None)
    client.update(status="CONSUMABLE", failureCodes=[], evidence={"proposalSha256":manifest["issuanceEvidence"]["proposalSha256"]})
    artifacts = {MANIFEST:encode(manifest),REGISTRY:encode(registry)}
    claim = dict(edition=edition,issuer=issuer,scope=scope,
                 manifestSha256=sha(artifacts[MANIFEST]),registrySha256=sha(artifacts[REGISTRY]))
    return artifacts, claim, compilation["candidate"]


def snapshots(candidate):
    return [candidate["catalog"], candidate["configuration"]["rules"],
            candidate["configuration"]["ui"], candidate["configuration"]["components"]]


def verify_persisted(raw, candidate):
    lines = raw.splitlines()
    require(len(lines)==1, "STAGED_REGISTRATION_MISSING_OR_MISMATCHED")
    blobs = lines[0].split("\t")
    require(len(blobs)==4, "REGISTRATION_SNAPSHOT_COUNT")
    for name,blob,expected in zip(("catalog","rule","ui","component"), blobs, snapshots(candidate)):
        # MySQL normalizes JSON whitespace/key order. Compare typed canonical
        # JSON, including the nested release and generation, before admission.
        require(encode(json.loads(bytes.fromhex(blob)))==encode(expected), "SNAPSHOT_DRIFT:"+name)


def registered(candidate,active=False):
    # Require durable registration, not an untrusted caller-supplied receipt.
    status = ("ACTIVE","ACTIVE") if active else ("DRAFT","STAGED")
    reason = "LOCAL_1000_REGISTRATION proposal="+sha((WORK/"registration-proposal.json").read_bytes())+" txn="
    hashes = [sha(encode(v)) for v in snapshots(candidate)]
    sql = f"""START TRANSACTION READ ONLY;
SELECT HEX(CAST(r.catalog_snapshot AS CHAR CHARACTER SET utf8mb4)),
 HEX(CAST(r.rule_snapshot AS CHAR CHARACTER SET utf8mb4)),
 HEX(CAST(r.ui_snapshot AS CHAR CHARACTER SET utf8mb4)),
 HEX(CAST(r.component_snapshot AS CHAR CHARACTER SET utf8mb4))
FROM aoo_game_release r
JOIN aoo_game_catalog c ON c.game_id=r.game_id
JOIN aoo_play_version v ON v.game_id=r.game_id AND v.play_version=r.play_version
JOIN aoo_game_release_region g ON g.release_id=r.release_id AND g.region_code='CN-51-01'
JOIN aoo_compiled_room_create_index i ON i.game_id=r.game_id AND i.release_id=r.release_id
 AND i.region_code=g.region_code AND i.play_version=r.play_version
WHERE c.game_id=1000 AND c.game_code='mahjong1000' AND c.provider_key='catalog.mahjong1000'
 AND r.play_version='mahjong1000-v1.0.0' AND r.release_id=1002026121701
 AND r.release_version=2026121701 AND i.index_generation=2026121701
 AND r.source_hash='{candidate["sourceHash"]}' AND r.bundle_hash=i.bundle_hash
 AND r.bundle_hash='{candidate["configuration"]["bundleHash"]}'
 AND r.catalog_hash='{hashes[0]}' AND r.rule_hash='{hashes[1]}'
 AND r.ui_hash='{hashes[2]}' AND r.component_hash='{hashes[3]}'
 AND c.status='{status[0]}' AND v.status='{status[0]}' AND v.default_region_code='CN-51-01'
 AND r.status='{status[1]}' AND g.status='{status[1]}' AND i.lifecycle_state='{status[1]}'
 AND BINARY LEFT(r.reason,{len(reason)})=BINARY '{reason}' AND IS_UUID(SUBSTRING(r.reason,{len(reason)+1}));
COMMIT;"""
    for value in [candidate["sourceHash"],candidate["configuration"]["bundleHash"]]:
        require(re.fullmatch("[0-9a-f]{64}",value),"INVALID_HASH")
    result=subprocess.run(["docker","exec","-i","aoo-mysql","sh","-c",
        'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -NB '+DATABASE],
        input=sql,text=True,capture_output=True,timeout=15,check=True)
    verify_persisted(result.stdout,candidate)


def require_pin(claim):
    match=re.search(r"^const approvedMahjong1000 = Object.freeze\((\[.*?\])\);",CHECK.read_text(),re.M|re.S)
    pin = {k:claim[k] for k in ("edition","manifestSha256","registrySha256")}
    require(match and pin in json.loads(match.group(1)),"INDEPENDENT_PAIR_APPROVAL_REQUIRED")


def verify(directory, claim, artifacts):
    for name,raw in artifacts.items():
        require((directory/name).read_bytes()==raw,"OUTPUT_DRIFT")
    result=subprocess.run(["node",str(CHECK),"--check-mahjong1000-publication",
        "--input",str(directory/REGISTRY),"--chengdu-runtime-manifest",str(directory/MANIFEST),
        "--chengdu-runtime-predecessor",str(BASE),"--mahjong-registry-predecessor",str(PRIOR)],
        capture_output=True,text=True,timeout=20,check=True)
    proof=json.loads(result.stdout)
    require(proof["ok"] is True and all(proof["releaseEdition" if k=="edition" else k]==v for k,v in claim.items()),
            "CLIENT_VERIFICATION_FAILED")
    with tempfile.TemporaryDirectory(dir=WORK) as temp:
        resource=Path(temp)/"target/generated-resources"/MANIFEST
        subprocess.run(["ruby",str(Path(__file__).with_name("project-runtime-metadata-classpath-resource.rb")),
            "--input",str(directory/MANIFEST),"--output",str(resource),"--expected-sha256",claim["manifestSha256"],
            "--expected-edition",claim["edition"]],check=True,capture_output=True,timeout=20)
        require(resource.read_bytes()==artifacts[MANIFEST],"PROJECTOR_DRIFT")


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action",choices=["inspect","preview","check-registration","check-consumers","issue","verify"])
    args=parser.parse_args()
    if args.action=="inspect":
        manifest,registry,row,client,request,compilation=reviewed_inputs()
        print(json.dumps(dict(status="UNSIGNED_INPUTS_CHECKED",sourceHash=row["sourceHash"],activationAllowed=False)))
        return
    if args.action=="check-registration":
        registered(reviewed_inputs()[-1]["candidate"])
        print(json.dumps(dict(registrationMatched=True)))
        return
    artifacts,claim,candidate=render()
    if args.action=="preview":
        print(json.dumps(dict(status="PENDING_INDEPENDENT_REVIEW",expected=claim)))
        return
    require_pin(claim)
    if args.action=="check-consumers":
        with tempfile.TemporaryDirectory(dir=WORK) as temp:
            staged=Path(temp)
            for name,raw in artifacts.items():
                (staged/name).write_bytes(raw)
            verify(staged,claim,artifacts)
        print(json.dumps(dict(status="ISOLATED_CONSUMERS_VERIFIED",activationAllowed=False,**claim)))
        return
    try:
        registered(candidate)
    except ValueError:
        if args.action!="verify":
            raise
        registered(candidate,active=True)
    destination=WORK/"issued-1000-r2"
    if args.action=="issue":
        require(not destination.exists(),"OUTPUT_ALREADY_EXISTS")
        with tempfile.TemporaryDirectory(dir=WORK) as temp:
            staged=Path(temp)/"checked"
            staged.mkdir()
            for name,raw in artifacts.items():
                (staged/name).write_bytes(raw)
            verify(staged,claim,artifacts)
            staged.rename(destination)
    else:
        verify(destination,claim,artifacts)
    print(json.dumps(dict(ok=True,**claim)))


if __name__=="__main__":
    try:
        main()
    except (OSError,ValueError,KeyError,subprocess.SubprocessError) as error:
        import sys
        print("REJECTED",str(error),file=sys.stderr)
        sys.exit(2)
