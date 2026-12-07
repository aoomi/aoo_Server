"""Build full reference-selection staging XML inside the current project only."""
import argparse
import json
import shutil
from pathlib import Path
import xml.etree.ElementTree as ET


def build(reference: Path, base: Path, server: Path, output: Path):
    configuration_root = Path(__file__).resolve().parents[1] / "config" / "xml"
    try:
        output.resolve().relative_to(configuration_root.resolve())
    except ValueError as error:
        raise ValueError("Migrated XML output must remain inside this project's config/xml directory") from error
    data = json.loads(reference.read_text(encoding="utf-8"))
    output.mkdir(parents=True, exist_ok=True)
    samples = server / "GameServer/DD_Game/sample"
    for name in ["chessRule_50.xml", "chessRule_52.xml", "chessAreaRule_150.xml", "chessAreaRule_110.xml"]:
        shutil.copy2(samples / name, output / name)
    game_root = ET.parse(base / "chessGame_5.xml").getroot()
    for game in data["games"]:
        code = game["code"]
        entry = next(g for g in game_root if g.get("gameCode") == code)
        entry.set("format", "chengdu-reference-v2")
        entry.set("referenceSource", "NewClient+NewServer")
        # NewServer glob_1.xml key12004, consumed by Room.checkGpsDistance.
        entry.set("referenceGpsMinimumDistanceMeters", "300")
        for child in list(entry):
            entry.remove(child)
        toggles = game["toggles"]

        def number(key, label):
            ET.SubElement(entry, "referenceField", {"key": key, "label": label, "control": "number",
                                                  "defaultJson": "1", "min": "0.01", "max": "21474836.47", "step": "0.01"})

        def field(key, label, control, choices):
            node = ET.SubElement(entry, "referenceField", {"key": key, "label": label, "control": control})
            for value, text, ids, default in choices:
                ET.SubElement(node, "option", {"valueJson": json.dumps(value, ensure_ascii=False), "label": text,
                                               "ruleIds": "|".join(map(str, ids)), "default": str(default).lower()})
            return node

        def prefab_field(part, key, label, values=None, control="radio"):
            choices = []
            matches = [t for t in toggles if f"/{part}/" in t["path"]]
            all_hidden = bool(matches) and not any(t["active"] for t in matches)
            for toggle in matches:
                if not toggle["active"] and not toggle["checked"] and not all_hidden:
                    continue
                tail = toggle["path"].split("/")[-1]
                ids = toggle["ruleIds"]
                if values is not None:
                    if tail not in values and not toggle["active"]:
                        continue
                    value, text = values[tail]
                elif ids:
                    value = int(toggle["rules"][0]["array"].split("|")[0])
                    text = toggle["rules"][0].get("memo", str(value))
                else:
                    value = int(tail)
                    text = str(value)
                if key in ["roundCount", "setCount"]:
                    text = str(value) + "局"
                elif key == "suitCount":
                    text = str(value) + "门"
                elif key == "cardsPerPlayer":
                    text = str(value) + "张"
                choices.append((value, text, ids, toggle["checked"]))
            node = field(key, label, control, choices)
            if all_hidden:
                node.set("visible", "false")

        number("baseScoreDisplay", "底分")
        prefab_field("DishNum", "roundCount" if code == "chengdu2001" else "setCount", "局数")
        field("playerCount" if code == "chengdu2001" else "playerNum", "人数", "radio",
              [(v, f"{v}人", [], v == game["composition"].get("playerCount", game["composition"].get("playerNum")))
               for v in ([2, 3] if code == "chengdu2001" else [2, 3, 4])])
        if code == "chengdu2001":
            field("cutPoker", "去掉3、4", "checkbox", [(True, "去掉3、4", [], game["composition"]["cutPoker"])])
            prefab_field("OperateTime", "operationTimeoutSeconds", "操作时间")
            prefab_field("PriorityCard", "referencePriority", "优先出牌", {"0": ("WINNER", "赢家先出"), "500095": ("SPADE_THREE", "黑桃3优先")})
            prefab_field("Bomb", "referenceBomb", "炸弹", {"500098": (5, "5分"), "500099": (10, "10分"), "500100": (20, "20分")})
            prefab_field("SanDaiEr", "referenceAttachments", "三带二/飞机带二", {"500045|500109": ("ANY_SHAPE", "不比较带牌牌型"), "500110|500111": ("MATCH_SHAPE", "比较带牌牌型")})
            prefab_field("Type/CheckBox", "referencePlay", "玩法", {
                "500106": ("four_with_two", "四带二"), "500105|500108": ("three_no_attachment", "三不带/飞机不带"),
                "500103": ("triple_ace_bomb", "3A算炸弹"), "500104": ("require_spade_three", "首张必出黑桃3")}, "checkbox")
            prefab_field("Pattern", "referencePatterns", "特殊牌型", {"500097": ("four_threes", "4个3直接赢")}, "checkbox")
            prefab_field("Else", "referenceRestrictions", "其他", {str(v): (str(v), text) for v, text in [
                (500069, "禁言"), (500131, "禁止互动"), (500067, "GPS限制"), (500068, "IP限制"), (500116, "自动流程"), (500118, "距离提示")]}, "checkbox")
            for players, cut, rule in [(2, False, 500093), (2, True, 500115), (3, False, 500094)]:
                ET.SubElement(entry, "referenceComposition", {"whenJson": json.dumps({"playerCount": players, "cutPoker": cut}), "ruleIds": str(rule)})
        else:
            prefab_field("RoomNum", "suitCount", "房数")
            prefab_field("CardNum", "cardsPerPlayer", "手牌张数")
            prefab_field("OperatorTime", "operationTimeoutSeconds", "操作时间")
            prefab_field("Multiple", "referenceFanCap", "封顶")
            prefab_field("TouchOneself", "referenceSelfDraw", "自摸")
            prefab_field("StripedFlower", "referenceKongFlower", "点杠花")
            prefab_field("Check", "referenceDrawAudit", "查叫")
            visible_type = {t["path"].split("/")[-1]: (t["path"].split("/")[-1], "、".join(r.get("memo", "") for r in t["rules"]))
                            for t in toggles if "/Type/CheckBox/" in t["path"] and t["active"]}
            prefab_field("Type/CheckBox", "referenceFanOptions", "玩法", visible_type, "checkbox")
            visible_else = {t["path"].split("/")[-1]: (t["path"].split("/")[-1], "、".join(r.get("memo", "") for r in t["rules"]))
                            for t in toggles if "/Else/CheckBox/" in t["path"] and t["active"]}
            prefab_field("Else/CheckBox", "referenceRestrictions", "其他", visible_else, "checkbox")
            hidden = [i for t in toggles if not t["active"] and t["checked"] for i in t["ruleIds"]]
            entry.set("fixedReferenceRuleIds", "|".join(map(str, hidden)))
            table = ET.parse(output / "chessRule_52.xml").getroot()
            allowed = set(next(g for g in ET.parse(output / "chessAreaRule_110.xml").getroot() if g.get("key") == "1100002").get("rule").split("|"))
            for r in table:
                if r.get("key") not in allowed:
                    continue
                array = [int(v) for v in r.get("array").split("|")]
                condition = {"playerNum": array[0], "cardsPerPlayer": array[1], "suitCount": array[3]}
                ids = r.get("key") + ("|520003" if array[3] == 3 else "")
                ET.SubElement(entry, "referenceComposition", {"whenJson": json.dumps(condition), "ruleIds": ids})
            # Explicit user decision: keep NewClient's selectable no-self-draw-bonus option.
            # Extend only the migrated table; the NewServer source remains untouched.
            tree = ET.parse(output / "chessAreaRule_110.xml")
            group = next(g for g in tree.getroot() if g.get("key") == "1100006")
            group.set("rule", "520004|520005|520006")
            group.set("defaultIndex", "2")
            group.set("text", "自摸无加成、自摸加底、自摸加番")
            group.set("migrationDecision", "KEEP_NEWCLIENT_SELECTABLE_OPTIONS")
            ET.indent(tree, space="  ")
            tree.write(output / "chessAreaRule_110.xml", encoding="utf-8", xml_declaration=True)
    ET.indent(game_root, space="  ")
    ET.ElementTree(game_root).write(output / "chessGame_5.xml", encoding="utf-8", xml_declaration=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reference", type=Path, default=Path("target/chengdu-reference.json"))
    parser.add_argument("--base", type=Path, default=Path("config/xml"))
    parser.add_argument("--server", type=Path, required=True)
    parser.add_argument("--output", type=Path, default=Path("config/xml/reference-staging"))
    args = parser.parse_args()
    build(args.reference, args.base, args.server, args.output)
