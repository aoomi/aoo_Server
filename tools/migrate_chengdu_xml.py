"""Create the reviewed two-game XML package; never modifies the NewServer source."""
import argparse
import hashlib
import json
from pathlib import Path
import xml.etree.ElementTree as ET


def migrate(samples: Path, target: Path, manifest: Path, client: Path):
    current = target / "chessGame_5.xml"
    if current.exists() and any(row.get("format") == "chengdu-reference-v2" for row in ET.parse(current).getroot()):
        raise ValueError("Refusing to replace the current reference-v2 configuration with the historical native-fields-v1 subset")
    target.mkdir(parents=True, exist_ok=True)
    names = ["chessGame_5.xml", "chessRule_50.xml", "chessRule_52.xml", "chessAreaRule_150.xml", "chessAreaRule_110.xml"]
    roots = {name: ET.parse(samples / name).getroot() for name in names}
    rules = {int(row.attrib["key"]): row for name in ["chessRule_50.xml", "chessRule_52.xml"] for row in roots[name]}
    metadata = {row["gameId"]: row for row in json.loads(manifest.read_text(encoding="utf-8"))["rows"]}
    report = []
    for old_key, game_id, code, name, family, table, bundle, source_module in [
        (10005, 2001, "chengdu2001", "成都跑得快", "poker:pao-de-kuai", 150, "paodekuai-common", "poker"),
        (10001, 1001, "chengdu1001", "成都麻将", "mahjong:xue-zhan", 110, "games-mahjong", "mahjong"),
    ]:
        entry = next(row for row in roots["chessGame_5.xml"] if int(row.attrib["key"]) == old_key)
        row = metadata[game_id]
        # Bundle source digest is explicitly a local-source artifact fingerprint, not a CDN build digest.
        resource = client / "assets/Games/Common/Scenes/GameRoom2D.scene"
        entry.attrib.update({"format": "native-fields-v1", "gameId": str(game_id), "gameCode": code,
                            "displayName": name, "categoryCode": "POKER" if game_id == 2001 else "MAHJONG",
                            "familyCode": family, "playVersion": row["playVersion"], "enabled": "true",
                            "regionScope": "CITY", "classificationRegionCode": row["regionCode"],
                            "classificationName": "成都", "regionType": "CITY", "sourceModule": source_module,
                            "releaseId": str(row["releaseId"]), "indexGeneration": str(row["indexGeneration"]),
                            "compatibilityFloor": "3.8.8", "endpoint": "${HALL_GAME_AUTHORITY_ROUTE}",
                            "bundle": bundle, "scene": "GameRoom2D", "componentsJson": "[]",
                            "bundleHash": hashlib.sha256(resource.read_bytes()).hexdigest(),
                            "bundleHashKind": "LOCAL_SOURCE_SCENE_SHA256", "roomMeasureKind": "ROUND_COUNT",
                            "smallSettleTemplate": "SmallSettleTpl_pdk_00" if game_id == 2001 else "SmallSettleTpl_00",
                            "bigSettleTemplate": "BigSettleTpl_00"})
        for key in ["snapshotSchemaVersion", "cardCodecVersion", "eventInterpreterVersion", "protocolVersion"]:
            entry.set(key, row[key])
        # Preserve all old rows, but only explicit modern fields below are exposed to this release.
        groups = {int(g.attrib["key"]): g for g in roots[f"chessAreaRule_{table}.xml"]}
        for g in groups.values():
            g.set("support", "UNAVAILABLE")
            g.set("reason", "旧规则组合尚未完成当前版本等价验证，禁止提交")

        def field(group_id, key, label, choices, default, array_index=0):
            group = groups[group_id]
            group.set("support", "SUPPORTED_SUBSET")
            group.attrib.pop("reason", None)
            f = ET.SubElement(group, "field", {"key": key, "label": label, "control": "radio"})
            for rule_id, text in choices:
                rule = rules[rule_id]
                ET.SubElement(f, "option", {"ruleId": str(rule_id), "arrayIndex": str(array_index),
                                          "label": text, "expectedType": rule.attrib["type"],
                                          "expectedArray": rule.attrib["array"], "default": str(rule_id == default).lower()})
            selected = {str(rule_id) for rule_id, _ in choices}
            for ref in group.attrib["rule"].split("|"):
                if ref not in selected:
                    ET.SubElement(group, "unavailable", {"ruleId": ref, "reason": "复合参数或当前实现未验证"})
            report.append({"gameId": game_id, "groupId": group_id, "field": key,
                           "rules": [rule_id for rule_id, _ in choices], "defaultRuleId": default})

        if game_id == 2001:
            field(1500001, "roundCount", "局数", [(500001, "8局"), (500002, "12局"), (500003, "16局")], 500001)
            field(1500002, "playerCount", "人数（48张牌库）", [(500093, "2人16张"), (500094, "3人16张")], 500093)
            field(1500003, "baseScore", "底分", [(500010, "1分")], 500010)
            field(1500007, "operationTimeoutSeconds", "操作时间", [(500070, "10秒"), (500071, "15秒"), (500072, "20秒")], 500070)
            # Old type 160 means bomb-count multiplication; it is not the current bombScore=fixed-points field.
            # Leave that group unavailable instead of silently changing scoring semantics.
            defaults = {"payerMode": "OWNER", "firstPlayRule": "winner_first", "deckMode": "STANDARD_48"}
            deck = rules[500092].attrib["array"]
            ET.SubElement(entry, "default", {"key": "deckCards", "ruleId": "500092", "expectedArray": deck})
        else:
            field(1100001, "setCount", "局数", [(520016, "8局"), (520017, "12局"), (520073, "16局")], 520016)
            field(1100002, "playerNum", "人数（13张、三门牌库）", [(520138, "2人"), (520049, "3人"), (520019, "4人")], 520019)
            defaults = {"payerMode": "OWNER"}
        for key, value in defaults.items():
            ET.SubElement(entry, "default", {"key": key, "json": json.dumps(value, ensure_ascii=False)})
    for name, root in roots.items():
        ET.indent(root, space="  ")
        ET.ElementTree(root).write(target / name, encoding="utf-8", xml_declaration=True)
    provenance = ET.Element("migration", {"source": str(samples), "status": "RELEASE_BINDING_REQUIRED"})
    for name in names:
        ET.SubElement(provenance, "file", {"name": name, "originalSha256": hashlib.sha256((samples / name).read_bytes()).hexdigest(),
                                          "migratedSha256": hashlib.sha256((target / name).read_bytes()).hexdigest()})
    ET.indent(provenance, space="  ")
    ET.ElementTree(provenance).write(target / "migration-source.xml", encoding="utf-8", xml_declaration=True)
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--samples", type=Path, required=True)
    parser.add_argument("--target", type=Path, default=Path("config/xml"))
    parser.add_argument("--manifest", type=Path, default=Path("tools/canonical-runtime-metadata-manifest.json"))
    parser.add_argument("--client", type=Path, default=Path("../aoo_Client"))
    args = parser.parse_args()
    print(json.dumps(migrate(args.samples, args.target, args.manifest, args.client), ensure_ascii=False, indent=2))
