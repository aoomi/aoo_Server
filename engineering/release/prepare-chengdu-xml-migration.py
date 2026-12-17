"""Reproduce the XML publication shape for review. No signing, connection or activation."""
import hashlib
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
WORK = ROOT / "work/scratch/mahjong1000-identity-issuance-prep"
BASE = ROOT / "Server/release-input/runtime-metadata-chengdu-xml-joint-20261210.json"
EXPECTED = "d96312208aec77f30eea336213729529807ca4cfa959c4fd8f12745f071069b7"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def canonical(data):
    return json.dumps(data, ensure_ascii=False, separators=(",", ":"), sort_keys=True).encode()


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def prepare(compiled, *, proposal=None):
    raw = BASE.read_bytes()
    require(sha(raw) == EXPECTED, "STALE_BASELINE")
    manifest = json.loads(raw)
    request = json.loads(Path(__file__).with_name("chengdu-1000-registration-request.json").read_bytes())
    for path, digest in request["baselineXml"].items():
        require(sha((ROOT / path).read_bytes()) == digest, "XML_DRIFT")
    require(sha((ROOT / request["candidateArtifact"]).read_bytes()) == request["candidateArtifactSha256"], "JAR_DRIFT")
    old, new = compiled["old"], compiled["candidate"]
    index = {r["gameId"]: r for r in manifest["rows"]}
    require(len(index) == len(manifest["rows"]) == 32 and 1000 not in index, "MEMBERSHIP")
    before = index[1001]
    require(old["sourceHash"] == before["sourceHash"], "OLD_COMPILATION_DRIFT")
    catalog = new["catalog"]
    target = dict(gameId=1000, gameCode="mahjong1000", playVersion="mahjong1000-v1.0.0",
                  releaseId=910000000001, indexGeneration=91000001)
    if proposal is not None:
        literals = proposal["proposed"]
        target.update(releaseId=literals["releaseId"], indexGeneration=literals["indexGeneration"])
        require(new["sourceHash"] == proposal["proposedSourceHash"], "PROPOSAL_SOURCE_DRIFT")
    for key in ("gameId", "gameCode", "playVersion", "releaseId", "indexGeneration"):
        require(old["catalog"][key] == before[key], "OLD_IDENTITY")
    require(catalog == {**old["catalog"], **target}, "CATALOG_DRIFT")
    config, prior = new["configuration"], old["configuration"]
    source = new["sourceHash"]
    require(re.fullmatch("[0-9a-f]{64}", source) and source != old["sourceHash"]
            and config["sourceHash"] == source, "SOURCE_DRIFT")
    require(config["rules"] == {**prior["rules"], **target, "sourceHash": source}, "RULE_DRIFT")
    require(config["ui"] == {**prior["ui"], "roomRuleSourceHash": source}
            and len(config["ui"]["roomCardCosts"]) == 9, "UI_OR_PRICING_DRIFT")
    require(config["bundleHash"] == prior["bundleHash"] and re.fullmatch("[0-9a-f]{64}", config["bundleHash"])
            and config["components"] == prior["components"] == [], "BUNDLE_DRIFT")
    for field in ("snapshotSchemaVersion", "protocolVersion", "cardCodecVersion", "eventInterpreterVersion"):
        require(config[field] == before[field], "PROTOCOL_DRIFT")
    snapshots = [canonical(x) for x in (catalog, config["rules"], config["ui"], [])]
    hashes = [sha(blob) for blob in snapshots]
    receipt = dict(kind="XML_SOURCE_PUBLICATION", changedGameIds=[1000], retiredGameIds=[1001],
                   unchangedGameCount=31, compilationSha256=sha(canonical(compiled)),
                   candidateArtifactSha256=request["candidateArtifactSha256"], testOnly=True)
    row = dict(before, **target, sourceHash=source, ruleContentHash=hashes[1],
               componentContentHash=hashes[3], sourceRevision=receipt["compilationSha256"],
               sourceArtifact=dict(configurationSource="NEWSERVER_XML", sourceHash=source,
                                   ruleContentHash=hashes[1], componentContentHash=hashes[3]),
               providerBinding=dict(providerClass=request["candidateProviderClass"],
                                    implementationEvidence=[request["candidateArtifact"]+"#sha256="+request["candidateArtifactSha256"]]),
               artifactVersion="unissued-xml-candidate", issuanceReason="Isolated migration review")
    result = {k: manifest[k] for k in ("schemaVersion", "manifestKind", "requiredFields")}
    result.update(manifestStatus="UNSIGNED_PREPARATION", consumable=False, activationAllowed=False,
                  releaseEdition="chengdu-1000-isolated", supersedes={"sha256": EXPECTED, "historicalReferenceOnly": True},
                  authority={"previousEdition": manifest["releaseEdition"], "kind": "UNSIGNED_REHEARSAL"},
                  issuanceEvidence=receipt, rows=[row if r["gameId"] == 1001 else r for r in manifest["rows"]])
    if proposal is not None:
        receipt.pop("testOnly")
        receipt["proposalSha256"] = sha((WORK / "registration-proposal.json").read_bytes())
        result["releaseEdition"] = "chengdu-xml-1000-local-20261217"
        result["authority"]["kind"] = "UNSIGNED_REGISTRATION_REVIEW"
        row["issuanceReason"] = "Chengdu XML identity migration under review"
        return result, None
    blobs = ",".join("CONVERT(0x" + b.hex() + " USING utf8mb4)" for b in snapshots)
    digests = ",".join("'" + digest + "'" for digest in hashes)
    sql = f"""-- Isolated rehearsal only. Derives DRAFT catalog and play version from the old Chengdu identity.
-- The session must set @review_actor to its actual numeric operator ID.
START TRANSACTION;
INSERT INTO aoo_game_catalog(game_id,game_code,display_name,category_code,family_code,
 provider_key,catalog_schema_version,status)
SELECT 1000,'mahjong1000',display_name,category_code,family_code,'catalog.mahjong1000',
 catalog_schema_version,'DRAFT' FROM aoo_game_catalog
 WHERE game_id=1001 AND game_code='chengdu1001' AND family_code='mahjong:xue-zhan'
 AND DATABASE()='aoo_isolated_chengdu1000' AND @review_actor>0;
SET @inserted_catalog=ROW_COUNT();
INSERT INTO aoo_play_version(game_id,play_version,default_region_code,rule_schema_version,
 ui_schema_version,component_schema_version,content_hash,status,compatibility_floor,created_by)
SELECT 1000,'mahjong1000-v1.0.0',default_region_code,rule_schema_version,
 ui_schema_version,component_schema_version,'{source}','DRAFT',compatibility_floor,@review_actor
 FROM aoo_play_version WHERE game_id=1001 AND play_version='chengdu1001-v1.0.0'
 AND default_region_code='CN-51-01' AND @inserted_catalog=1 AND DATABASE()='aoo_isolated_chengdu1000';
SET @inserted_version=ROW_COUNT();
INSERT INTO aoo_game_release(release_id, game_id, play_version, snapshot_schema_version,
 card_codec_version,event_interpreter_version,protocol_version,source_hash,release_version,
 release_scope,catalog_snapshot,rule_snapshot,ui_snapshot,component_snapshot,catalog_hash,
 rule_hash,ui_hash,component_hash,bundle_hash,status,rollout_percent,created_by,reason)
SELECT 910000000001,1000,'mahjong1000-v1.0.0',snapshot_schema_version,card_codec_version,
 event_interpreter_version,protocol_version,'{source}',91000001,release_scope,
 {blobs},{digests},'{config["bundleHash"]}','STAGED',0,@review_actor,'XML migration rehearsal'
FROM aoo_game_release WHERE release_id=1003026121001 AND game_id=1001
 AND @inserted_version=1 AND source_hash='{old["sourceHash"]}' AND DATABASE()='aoo_isolated_chengdu1000'
 AND @review_actor>0;
SET @inserted_release=ROW_COUNT();
INSERT INTO aoo_game_release_region(release_id,region_code,rollout_percent,status)
 SELECT 910000000001,'CN-51-01',0,'STAGED' WHERE @inserted_release=1 AND DATABASE()='aoo_isolated_chengdu1000';
INSERT INTO aoo_compiled_room_create_index(game_id,region_code,play_version,index_generation,
 release_id,component_chain,rule_validator,ui_schema,lookup_hash,bundle_hash,lifecycle_state)
 SELECT 1000,'CN-51-01','mahjong1000-v1.0.0',91000001,910000000001,JSON_ARRAY(),JSON_OBJECT(),
 JSON_OBJECT(),SHA2('XML_PUBLICATION_IDENTITY:910000000001:CN-51-01',256),'{config["bundleHash"]}','STAGED'
 WHERE @inserted_release=1 AND DATABASE()='aoo_isolated_chengdu1000';
SELECT @inserted_release, ROW_COUNT() AS staged_index_count;
ROLLBACK;
"""
    return result, sql


if __name__ == "__main__":
    result, sql = prepare(json.loads((WORK / "xml-compile.json").read_bytes()))
    (WORK / "xml-1000-UNSIGNED.json").write_bytes(canonical(result))
    (WORK / "xml-1000-REHEARSAL.sql").write_text(sql)
