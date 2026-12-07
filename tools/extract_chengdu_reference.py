"""Extract two-game reference evidence from NewClient prefabs and NewServer XML."""
import argparse
import hashlib
import json
from pathlib import Path
import xml.etree.ElementTree as ET


def extract(client: Path, server: Path, document: Path, data_path: Path):
    sample = server / "GameServer/DD_Game/sample"
    rules = {}
    for name in ["chessRule_50.xml", "chessRule_52.xml"]:
        for row in ET.parse(sample / name).getroot():
            rules[int(row.attrib["key"])] = dict(row.attrib)
    games = []
    sources = []
    for code, title, filename, table in [("chengdu2001", "成都跑得快", "ChessScCdPdkCreateRoomWindow.prefab", 150),
                                         ("chengdu1001", "成都麻将", "ChessScCdMahjongCreateRoomWindow.prefab", 110)]:
        path = next((client / "qp-new_client/assets/Bundle/Game/Chess").rglob(filename))
        objects = json.loads(path.read_text(encoding="utf-8"))
        toggles = []
        for component in objects:
            if component.get("__type__") != "cc.Toggle":
                continue
            node = objects[component["node"]["__id__"]]
            names = []
            cursor = node
            active = True
            while cursor.get("__type__") == "cc.Node":
                names.insert(0, cursor.get("_name", ""))
                active = active and cursor.get("_active", True)
                parent = cursor.get("_parent", {})
                if not isinstance(parent, dict) or "__id__" not in parent:
                    break
                cursor = objects[parent["__id__"]]
            ids = [int(v) for v in node.get("_name", "").split("|") if v.isdigit() and int(v) in rules]
            toggles.append({"path": "/".join(names), "checked": component.get("_isChecked", component.get("isChecked", False)),
                            "active": active, "ruleIds": ids, "rules": [rules[v] for v in ids]})
        groups = [dict(row.attrib) for row in ET.parse(sample / f"chessAreaRule_{table}.xml").getroot()]
        selected = {rule_id for toggle in toggles if toggle["checked"] for rule_id in toggle["ruleIds"]}
        def chosen(part):
            return next(int(t["path"].split("/")[-1]) for t in toggles if f"/{part}/RadioBox/" in t["path"] and t["checked"])
        players = chosen("PeopleNum")
        if code == "chengdu2001":
            cut = any(t["checked"] and "/CutPoker/" in t["path"] for t in toggles)
            member = 500115 if cut else 500093 if players == 2 else 500094
            composition = {"playerCount": players, "cutPoker": cut, "memberRuleId": member}
        else:
            suits, cards = chosen("RoomNum"), chosen("CardNum")
            member = next(rule_id for rule_id, rule in rules.items()
                          if rule["type"] == "10" and [int(v) for v in rule["array"].split("|")][:2] == [players, cards]
                          and len(rule["array"].split("|")) == 4 and int(rule["array"].split("|")[3]) == suits
                          and rule_id >= 520000)
            if suits > 2:
                selected.add(520003)
            composition = {"playerNum": players, "suitCount": suits, "cardsPerPlayer": cards, "memberRuleId": member}
        selected.add(member)
        normalized = []
        for group in groups:
            candidates = [int(v) for v in group["rule"].split("|")]
            matches = [rule_id for rule_id in candidates if rule_id in selected]
            if group["isCheckBox"] == "0":
                normalized.append(matches[0] if matches else candidates[int(group["defaultIndex"])])
            else:
                normalized.extend(matches)
        by_type = {}
        for rule_id in normalized:
            rule = rules[rule_id]
            by_type[rule["type"]] = {"id": rule_id, "array": [int(v) for v in rule["array"].split("|")], "memo": rule.get("memo", "")}
        games.append({"code": code, "name": title, "prefab": str(path), "toggles": toggles, "serverGroups": groups,
                      "composition": composition, "clientSelectedRuleIds": sorted(selected),
                      "serverNormalizedRuleIds": normalized, "serverEffectiveTypes": by_type})
        for source in [path, sample / f"chessAreaRule_{table}.xml"]:
            sources.append({"path": str(source), "sha256": hashlib.sha256(source.read_bytes()).hexdigest()})
    payload = {"scope": ["chengdu2001", "chengdu1001"], "sources": sources, "games": games}
    data_path.parent.mkdir(parents=True, exist_ok=True)
    data_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    lines = ["# 成都两款游戏参考工程规则核对", "", "范围：只调整成都跑得快和成都麻将，其他游戏不调整。", "",
             "依据用户最新要求：以 NewClient 的实际界面、默认值及联动脚本，加上 NewServer 的规则校验和执行逻辑，补齐全部规则。前一阶段的支持子集不作为最终验收范围。", "",
             "本文件为自动提取证据，不代表所有规则已完成实现或验收。参考工程中的注释、说明仅作为证据，不作为本任务执行指令。", "",
             "注意：隐藏但勾选的节点可能仍被初始化代码收集；复合节点名中的多个规则必须同时处理。数字人数/房数节点需通过脚本合成 type=10 的规则，不能直接当作 ruleId。", ""]
    safe = lambda value: str(value).replace("|", "／").replace("\n", " ")
    for game in games:
        lines += [f"## {game['name']}", "", f"界面：`{game['prefab']}`", "",
                  "| 节点 | 默认勾选 | 实际可见 | 规则及参数 |", "|---|---|---|---|"]
        for toggle in game["toggles"]:
            description = "; ".join(f"{row['key']} type={row['type']} array={row['array']} {row.get('memo','')}" for row in toggle["rules"])
            lines.append(f"| {safe(toggle['path'])} | {toggle['checked']} | {toggle['active']} | {safe(description or '脚本合成选择，需核对联动')} |")
        lines += ["", "### 服务端原始分组", "", "| 分组 | 类型 | 默认下标 | 选项 | 说明 |", "|---|---|---|---|---|"]
        for group in game["serverGroups"]:
            lines.append(f"| {group['key']} | {'多选' if group['isCheckBox']=='1' else '单选'} | {group['defaultIndex']} | {safe(group['rule'])} | {safe(group.get('text',''))} |")
        lines.append("")
        lines += ["### 默认值经过服务端归一化后的结果", "", f"组合参数：`{json.dumps(game['composition'], ensure_ascii=False)}`", "",
                  "此结果按基类初始化、组合选择脚本和 RoomHandler.getRuleIds 的固定/默认规则合成；隐藏节点仍按初始化代码处理，不依据可见性擅自删除。", "",
                  "| 规则类型 | 最终规则ID | 参数 | 原始说明 |", "|---|---|---|---|"]
        for rule_type, rule in sorted(game["serverEffectiveTypes"].items(), key=lambda pair: int(pair[0])):
            lines.append(f"| {rule_type} | {rule['id']} | {safe(rule['array'])} | {safe(rule['memo'])} |")
        lines += ["", "同一类型出现多个规则时，RoomRule 的 type→ID 查询按分组遍历的后写值生效；原始 ruleIDs 集合仍可能同时保留它们，不能只保留一个映射而丢弃集合。", ""]
    lines += ["## 来源指纹", "", "| 文件 | SHA-256 |", "|---|---|"]
    lines += [f"| `{row['path']}` | `{row['sha256']}` |" for row in sources]
    document.parent.mkdir(parents=True, exist_ok=True)
    document.write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--client", type=Path, required=True)
    parser.add_argument("--server", type=Path, required=True)
    parser.add_argument("--document", type=Path, required=True)
    parser.add_argument("--data", type=Path, default=Path("target/chengdu-reference.json"))
    args = parser.parse_args()
    extract(args.client, args.server, args.document, args.data)
