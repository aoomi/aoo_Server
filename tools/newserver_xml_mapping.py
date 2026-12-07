"""Generate review-only mappings for the first two games. Never edits NewServer files."""
from __future__ import annotations
import argparse
from pathlib import Path
import xml.etree.ElementTree as ET

GAMES = (
    (10005, 2001, "chengdu2001", "成都跑得快", "POKER", "poker:pao-de-kuai", "roundCount", "playerCount"),
    (10001, 1001, "chengdu1001", "成都麻将", "MAHJONG", "mahjong:xue-zhan", "setCount", "playerNum"),
)


def read(path: Path) -> ET.Element:
    value = path.read_bytes()
    if b"<!DOCTYPE" in value.upper():
        raise ValueError(f"DOCTYPE is not allowed: {path}")
    return ET.fromstring(value)


def generate(samples: Path, output: Path, report: Path) -> None:
    legacy = {int(row.attrib["key"]): row for row in read(samples / "chessGame_5.xml")}
    rules = {}
    for file in sorted(samples.glob("chessRule_*.xml")):
        for row in read(file):
            key = int(row.attrib["key"])
            if key in rules:
                raise ValueError(f"duplicate rule key: {key}")
            rules[key] = row
    result = ET.Element("games", {"status": "REVIEW_REQUIRED"})
    result.append(ET.Comment("Disabled review drafts. Complete EVERY runtime assignment and deployment field before XML cutover."))
    lines = ["# 成都两款游戏 XML 映射盘点", "", "状态：待完成运行规则映射及发布绑定，不能直接用于生产切换。", "",
             f"读取目录：`{samples.as_posix()}`", "",
             "候选绑定按旧表 area=1、麻将 type=1、跑得快 type=5，与当前成都玩法基线核对；不自动开放游戏。", ""]
    for old_key, game_id, code, name, category, family, rounds, players in GAMES:
        old = legacy[old_key]
        table = int(old.attrib["area"]) * 100 + int(old.attrib["type"]) * 10
        attributes = {"enabled": "false", "legacyKey": str(old_key), "gameId": str(game_id), "code": code,
                      "displayName": name, "category": category, "family": family, "playVersion": f"{code}-v1.0.0",
                      "regionCode": "CN-51-01", "regionName": "成都", "regionType": "CITY", "sourceModule": "",
                      "releaseId": "", "indexGeneration": "", "compatibilityFloor": "3.8.8", "endpoint": "",
                      "bundle": "", "scene": "", "componentsJson": "[]", "bundleHash": "",
                      "snapshotSchemaVersion": "room-snapshot-v1", "cardCodecVersion": "card-v3",
                      "eventInterpreterVersion": "events-v4", "protocolVersion": "protocol-v2"}
        game = ET.SubElement(result, "game", attributes)
        groups = list(read(samples / f"chessAreaRule_{table}.xml"))
        lines += [f"## {name}", "", f"旧 key：`{old_key}`；现有身份：`{game_id}/{code}`；分组表：`chessAreaRule_{table}.xml`。", "",
                  "| 分组 | 原始说明 | 规则 ID | 映射状态 |", "|---|---|---|---|"]
        for row in groups:
            group_id = row.attrib["key"]
            group = ET.SubElement(game, "group", {"id": group_id, "key": f"xmlGroup{group_id}", "label": row.get("text", "")})
            candidates = []
            for rule_id in row.attrib["rule"].split("|"):
                rule = rules[int(rule_id)]
                option = ET.SubElement(group, "option", {"ruleId": rule_id, "label": rule.get("memo", ""),
                                                        "expectedType": rule.attrib["type"], "expectedArray": rule.get("array", "")})
                # Only straightforward numeric candidates. Compound/member/deck/governance semantics
                # still require full review; a candidate is not proof that the whole game is runnable.
                target = {"8": rounds, "10": players, "28": "baseScore"}.get(rule.attrib["type"])
                if target:
                    ET.SubElement(option, "set", {"key": target, "arrayIndex": "0"})
                    candidates.append(target)
                else:
                    option.set("runtimeStatus", "UNMAPPED")
            status = "含数值映射候选，仍需核对完整语义" if candidates else "待补运行字段映射"
            escape = lambda value: value.replace("|", "／").replace("\n", " ")
            lines.append(f"| {group_id} | {escape(row.get('text', ''))} | {escape(row.attrib['rule'])} | {status} |")
        lines.append("")
    output.parent.mkdir(parents=True, exist_ok=True)
    report.parent.mkdir(parents=True, exist_ok=True)
    ET.indent(result, space="  ")
    ET.ElementTree(result).write(output, encoding="utf-8", xml_declaration=True)
    report.write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--samples", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    generate(args.samples.resolve(), args.output.resolve(), args.report.resolve())
