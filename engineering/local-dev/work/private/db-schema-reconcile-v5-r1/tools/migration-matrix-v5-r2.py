#!/usr/bin/env python3
"""Generate the D3A R2 migration/object drift evidence without emitting row values."""
from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import zlib
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[6]
MIGRATIONS = ROOT / "database/migrations"
EVIDENCE = Path(__file__).resolve().parents[1] / "evidence"
CONNECTOR = Path("/tmp/aoo-backend-min-build-r5/m2/repository/com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar")
BOUNDARY = "V20261006_02__align_special_poker_runtime_identity.sql"


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def split_top_level(value: str) -> list[str]:
    result, start, depth, quote = [], 0, 0, None
    for i, char in enumerate(value):
        if quote:
            if char == quote and (i == 0 or value[i - 1] != "\\"):
                quote = None
            continue
        if char in "'\"`":
            quote = char
        elif char == "(":
            depth += 1
        elif char == ")":
            depth -= 1
        elif char == "," and depth == 0:
            result.append(value[start:i].strip())
            start = i + 1
    result.append(value[start:].strip())
    return [item for item in result if item]


def balanced_body(sql: str, open_at: int) -> tuple[str, int]:
    depth, quote = 0, None
    for i in range(open_at, len(sql)):
        char = sql[i]
        if quote:
            if char == quote and sql[i - 1] != "\\":
                quote = None
            continue
        if char in "'\"`":
            quote = char
        elif char == "(":
            depth += 1
        elif char == ")":
            depth -= 1
            if depth == 0:
                return sql[open_at + 1:i], i
    return "", open_at


def object_ref(token: str, default_schema: str) -> tuple[str, str]:
    parts = [part.strip(" `") for part in token.split(".")]
    return (parts[-2], parts[-1]) if len(parts) > 1 else (default_schema, parts[0])


def column_pred(schema: str, table: str, text: str, after: str | None = None, ordinal: int | None = None) -> dict:
    match = re.match(r"`?([A-Za-z0-9_]+)`?\s+(.+)$", text.strip(), re.S)
    if not match:
        return {}
    name, rest = match.groups()
    type_match = re.match(r"([A-Za-z]+(?:\s*\([^)]*\))?(?:\s+UNSIGNED)?)", rest, re.I)
    if not type_match:
        return {}
    nullability = "NOT NULL" not in rest.upper()
    default_match = re.search(r"\bDEFAULT\s+((?:'[^']*')|(?:\S+))", rest, re.I)
    after_match = re.search(r"\bAFTER\s+`?([A-Za-z0-9_]+)`?", rest, re.I)
    predicate = {"kind": "column", "schema": schema, "table": table, "name": name,
            "columnType": re.sub(r"\s+", " ", type_match.group(1)).lower(),
            "nullable": nullability,
            "default": default_match.group(1) if default_match else None}
    if ordinal is not None:
        predicate["ordinal"] = ordinal
    elif after_match or after is not None:
        predicate["after"] = after_match.group(1) if after_match else after
    return predicate


def parse_migration(path: Path, default_schema: str) -> dict:
    raw = path.read_bytes()
    sql = raw.decode("utf-8")
    active = re.sub(r"--[^\n]*", "", sql)
    predicates: list[dict] = []
    affected: set[tuple[str, str]] = set()

    reference_pattern = re.compile(
        r"\b(?:ALTER\s+TABLE|CREATE\s+TABLE(?:\s+IF\s+NOT\s+EXISTS)?|INSERT\s+INTO|UPDATE|DELETE\s+FROM|REFERENCES)\s+((?:`?[A-Za-z0-9_]+`?\.)?`?[A-Za-z0-9_]+`?)",
        re.I,
    )
    for match in reference_pattern.finditer(active):
        reference = object_ref(match.group(1), default_schema)
        if reference[1].startswith("aoo_"):
            affected.add(reference)

    # Every referenced table is an explicit expected/current predicate.
    for schema, table in sorted(affected):
        predicates.append({"kind": "table", "schema": schema, "table": table, "exists": True})

    alter_pattern = re.compile(r"\bALTER\s+TABLE\s+((?:`?[A-Za-z0-9_]+`?\.)?`?[A-Za-z0-9_]+`?)\s+(.*?);", re.I | re.S)
    for match in alter_pattern.finditer(active):
        schema, table = object_ref(match.group(1), default_schema)
        for action in split_top_level(match.group(2)):
            add_col = re.match(r"ADD\s+(?:COLUMN\s+)?(.+)$", action, re.I | re.S)
            if add_col and not re.match(r"ADD\s+(?:CONSTRAINT|UNIQUE|KEY|INDEX|PRIMARY|FOREIGN|CHECK)\b", action, re.I):
                pred = column_pred(schema, table, add_col.group(1))
                if pred:
                    predicates.append(pred)
            index = re.match(r"ADD\s+(UNIQUE\s+)?(?:KEY|INDEX)\s+`?([A-Za-z0-9_]+)`?\s*\(([^)]*)\)", action, re.I | re.S)
            if index:
                columns = [part.strip().strip("`").split()[0] for part in split_top_level(index.group(3))]
                predicates.append({"kind": "index", "schema": schema, "table": table, "name": index.group(2), "exists": True, "unique": bool(index.group(1)), "columns": columns})
            drop_index = re.match(r"DROP\s+(?:INDEX|KEY)\s+`?([A-Za-z0-9_]+)`?", action, re.I)
            if drop_index:
                predicates.append({"kind": "index", "schema": schema, "table": table, "name": drop_index.group(1), "exists": False})
            fk = re.match(r"ADD\s+CONSTRAINT\s+`?([A-Za-z0-9_]+)`?\s+FOREIGN\s+KEY\s*\(([^)]*)\)\s+REFERENCES\s+((?:`?[A-Za-z0-9_]+`?\.)?`?[A-Za-z0-9_]+`?)\s*\(([^)]*)\)(.*)", action, re.I | re.S)
            if fk:
                ref_schema, ref_table = object_ref(fk.group(3), default_schema)
                tail = fk.group(5)
                delete = re.search(r"ON\s+DELETE\s+(RESTRICT|CASCADE|SET\s+NULL|NO\s+ACTION)", tail, re.I)
                update = re.search(r"ON\s+UPDATE\s+(RESTRICT|CASCADE|SET\s+NULL|NO\s+ACTION)", tail, re.I)
                predicates.append({"kind": "foreignKey", "schema": schema, "table": table, "name": fk.group(1),
                    "columns": [v.strip().strip("`") for v in fk.group(2).split(",")], "referencedSchema": ref_schema,
                    "referencedTable": ref_table, "referencedColumns": [v.strip().strip("`") for v in fk.group(4).split(",")],
                    "deleteRule": delete.group(1).upper().replace("  ", " ") if delete else "NO ACTION",
                    "updateRule": update.group(1).upper().replace("  ", " ") if update else "NO ACTION"})
            check = re.match(r"ADD\s+CONSTRAINT\s+`?([A-Za-z0-9_]+)`?\s+CHECK\s*\(", action, re.I)
            if check:
                open_at = action.upper().find("CHECK") + action[action.upper().find("CHECK"):].find("(")
                body, _ = balanced_body(action, open_at)
                predicates.append({"kind": "check", "schema": schema, "table": table, "name": check.group(1), "expressionDigest": sha256(re.sub(r"\s+", " ", body.strip()).encode())})

    create_pattern = re.compile(r"\bCREATE\s+TABLE(?:\s+IF\s+NOT\s+EXISTS)?\s+((?:`?[A-Za-z0-9_]+`?\.)?`?[A-Za-z0-9_]+`?)\s*\(", re.I)
    for match in create_pattern.finditer(active):
        schema, table = object_ref(match.group(1), default_schema)
        body, _ = balanced_body(active, match.end() - 1)
        previous = None
        column_ordinal = 0
        for item in split_top_level(body):
            if not re.match(r"(?:PRIMARY|UNIQUE|KEY|INDEX|CONSTRAINT|FOREIGN|CHECK)\b", item, re.I):
                column_ordinal += 1
                pred = column_pred(schema, table, item, previous, column_ordinal)
                if pred:
                    pred["after"] = previous
                    predicates.append(pred)
                    previous = pred["name"]
            index = re.match(r"(?:UNIQUE\s+)?(?:KEY|INDEX)\s+`?([A-Za-z0-9_]+)`?\s*\(([^)]*)\)", item, re.I)
            if index:
                predicates.append({"kind": "index", "schema": schema, "table": table, "name": index.group(1),
                    "exists": True, "unique": item.lstrip().upper().startswith("UNIQUE"), "columns": [v.strip().strip("`").split()[0] for v in index.group(2).split(",")]})
            primary = re.match(r"PRIMARY\s+KEY\s*\(([^)]*)\)", item, re.I)
            if primary:
                predicates.append({"kind": "index", "schema": schema, "table": table, "name": "PRIMARY", "exists": True,
                    "unique": True, "columns": [v.strip().strip("`").split()[0] for v in primary.group(1).split(",")]})
            fk = re.match(r"CONSTRAINT\s+`?([A-Za-z0-9_]+)`?\s+FOREIGN\s+KEY\s*\(([^)]*)\)\s+REFERENCES\s+((?:`?[A-Za-z0-9_]+`?\.)?`?[A-Za-z0-9_]+`?)\s*\(([^)]*)\)(.*)", item, re.I | re.S)
            if fk:
                ref_schema, ref_table = object_ref(fk.group(3), default_schema)
                delete = re.search(r"ON\s+DELETE\s+(RESTRICT|CASCADE|SET\s+NULL|NO\s+ACTION)", fk.group(5), re.I)
                update = re.search(r"ON\s+UPDATE\s+(RESTRICT|CASCADE|SET\s+NULL|NO\s+ACTION)", fk.group(5), re.I)
                predicates.append({"kind": "foreignKey", "schema": schema, "table": table, "name": fk.group(1),
                    "columns": [v.strip().strip("`") for v in fk.group(2).split(",")], "referencedSchema": ref_schema,
                    "referencedTable": ref_table, "referencedColumns": [v.strip().strip("`") for v in fk.group(4).split(",")],
                    "deleteRule": delete.group(1).upper().replace("  ", " ") if delete else "NO ACTION",
                    "updateRule": update.group(1).upper().replace("  ", " ") if update else "NO ACTION"})
            check = re.match(r"CONSTRAINT\s+`?([A-Za-z0-9_]+)`?\s+CHECK\s*\(", item, re.I)
            if check:
                open_at = item.upper().find("CHECK") + item[item.upper().find("CHECK"):].find("(")
                expression, _ = balanced_body(item, open_at)
                predicates.append({"kind": "check", "schema": schema, "table": table, "name": check.group(1),
                    "expressionDigest": sha256(re.sub(r"\s+", " ", expression.strip()).encode())})

    trigger_pattern = re.compile(r"CREATE\s+TRIGGER\s+`?([A-Za-z0-9_]+)`?\s+(BEFORE|AFTER)\s+(INSERT|UPDATE|DELETE)\s+ON\s+((?:`?[A-Za-z0-9_]+`?\.)?`?[A-Za-z0-9_]+`?)\s+FOR\s+EACH\s+ROW\s+(.*?)(?=\nEND\$\$|\$\$)", re.I | re.S)
    for match in trigger_pattern.finditer(active):
        schema, table = object_ref(match.group(4), default_schema)
        predicates.append({"kind": "trigger", "schema": schema, "table": table, "name": match.group(1),
            "timing": match.group(2).upper(), "event": match.group(3).upper(),
            "bodyDigest": sha256(re.sub(r"\s+", " ", match.group(5).strip()).encode())})

    crc = 0
    for line in sql.splitlines():
        crc = zlib.crc32(line.encode(), crc)
    if crc >= 2**31:
        crc -= 2**32
    version = path.name.split("__", 1)[0][1:].replace("_", ".")
    dml = sorted({reference for pattern in (
        r"\bINSERT\s+INTO\s+((?:`?[A-Za-z0-9_]+`?\.)?`?[A-Za-z0-9_]+`?)",
        r"\bUPDATE\s+((?:`?[A-Za-z0-9_]+`?\.)?`?[A-Za-z0-9_]+`?)",
        r"\bDELETE\s+FROM\s+((?:`?[A-Za-z0-9_]+`?\.)?`?[A-Za-z0-9_]+`?)",
    ) for m in re.finditer(pattern, active, re.I)
        for reference in [object_ref(m.group(1), default_schema)] if reference[1].startswith("aoo_")})
    return {"path": str(path.relative_to(ROOT)), "version": version, "sha256": sha256(raw), "flywayChecksum": crc,
            "affectedObjects": [{"schema": s, "table": t} for s, t in sorted(affected)], "expectedPredicates": predicates,
            "dmlObjects": [{"schema": s, "table": t} for s, t in dml],
            "risk": {"duplicateVersion": version == "20261017.01", "foreignSchema": any(s != default_schema for s, _ in affected),
                     "destructive": bool(re.search(r"\b(?:DROP|TRUNCATE|DELETE\s+FROM)\b", active, re.I)),
                     "backfill": bool(re.search(r"\b(?:INSERT\s+INTO|UPDATE)\b", active, re.I))}}


def db_snapshot(schemas: list[str], objects: list[tuple[str, str]]) -> dict:
    object_csv = ",".join(f"{s}.{t}" for s, t in objects)
    schema_csv = ",".join(schemas)
    env = os.environ.copy()
    env["AOO_MATRIX_OBJECTS"] = object_csv
    env["AOO_MATRIX_SCHEMAS"] = schema_csv
    jshell = r'''
import java.sql.*; import java.security.*; import java.nio.charset.*; import java.util.*;
String url="jdbc:mysql://"+System.getenv("AOO_LOCAL_MYSQL_HOST")+":"+System.getenv("AOO_LOCAL_MYSQL_PORT")+"/"+System.getenv("AOO_LOCAL_MYSQL_DATABASE")+"?sslMode=DISABLED&allowPublicKeyRetrieval=true&serverTimezone=UTC";
Connection c=DriverManager.getConnection(url,System.getenv("AOO_LOCAL_MYSQL_USER"),System.getenv("AOO_LOCAL_MYSQL_PASSWORD")); c.setReadOnly(true); c.setAutoCommit(false); c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
String hx(byte[] b){return HexFormat.of().formatHex(b);} void up(MessageDigest d,String v){byte[] b=v==null?new byte[0]:v.getBytes(StandardCharsets.UTF_8);d.update((byte)(b.length>>>24));d.update((byte)(b.length>>>16));d.update((byte)(b.length>>>8));d.update((byte)b.length);d.update(b);} String esc(String v){return v==null?"":v.replace("%","%25").replace("|","%7C").replace("\n","%0A").replace("\r","%0D");}
Set<String> wanted=new TreeSet<>(Arrays.asList(System.getenv("AOO_MATRIX_OBJECTS").split(",")));
for(String key:wanted){String[] q=key.split("\\.",2);String s=q[0],t=q[1];try(PreparedStatement p=c.prepareStatement("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA=? AND TABLE_NAME=?")){p.setString(1,s);p.setString(2,t);try(ResultSet r=p.executeQuery()){r.next();System.out.println("E|TABLE|"+esc(s)+"|"+esc(t)+"|"+r.getInt(1));}}try(PreparedStatement p=c.prepareStatement("SELECT COLUMN_NAME,ORDINAL_POSITION,COLUMN_TYPE,IS_NULLABLE,COLUMN_DEFAULT,EXTRA FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY ORDINAL_POSITION")){p.setString(1,s);p.setString(2,t);try(ResultSet r=p.executeQuery()){while(r.next())System.out.println("E|COLUMN|"+esc(s)+"|"+esc(t)+"|"+esc(r.getString(1))+"|"+r.getInt(2)+"|"+esc(r.getString(3))+"|"+esc(r.getString(4))+"|"+esc(r.getString(5))+"|"+esc(r.getString(6)));}}try(PreparedStatement p=c.prepareStatement("SELECT INDEX_NAME,NON_UNIQUE,SEQ_IN_INDEX,COLUMN_NAME FROM INFORMATION_SCHEMA.STATISTICS WHERE TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY INDEX_NAME,SEQ_IN_INDEX")){p.setString(1,s);p.setString(2,t);try(ResultSet r=p.executeQuery()){while(r.next())System.out.println("E|INDEX|"+esc(s)+"|"+esc(t)+"|"+esc(r.getString(1))+"|"+r.getInt(2)+"|"+r.getInt(3)+"|"+esc(r.getString(4)));}}try(PreparedStatement p=c.prepareStatement("SELECT tc.CONSTRAINT_NAME,cc.CHECK_CLAUSE FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS tc JOIN INFORMATION_SCHEMA.CHECK_CONSTRAINTS cc ON cc.CONSTRAINT_SCHEMA=tc.CONSTRAINT_SCHEMA AND cc.CONSTRAINT_NAME=tc.CONSTRAINT_NAME WHERE tc.CONSTRAINT_SCHEMA=? AND tc.TABLE_NAME=? AND tc.CONSTRAINT_TYPE='CHECK' ORDER BY tc.CONSTRAINT_NAME")){p.setString(1,s);p.setString(2,t);try(ResultSet r=p.executeQuery()){while(r.next()){MessageDigest d=MessageDigest.getInstance("SHA-256");up(d,r.getString(2).replaceAll("\\s+"," ").trim());System.out.println("E|CHECK|"+esc(s)+"|"+esc(t)+"|"+esc(r.getString(1))+"|"+hx(d.digest()));}}}catch(Exception ignored){}
try(PreparedStatement p=c.prepareStatement("SELECT k.CONSTRAINT_NAME,k.ORDINAL_POSITION,k.COLUMN_NAME,k.REFERENCED_TABLE_SCHEMA,k.REFERENCED_TABLE_NAME,k.REFERENCED_COLUMN_NAME,rc.UPDATE_RULE,rc.DELETE_RULE FROM INFORMATION_SCHEMA.KEY_COLUMN_USAGE k JOIN INFORMATION_SCHEMA.REFERENTIAL_CONSTRAINTS rc ON rc.CONSTRAINT_SCHEMA=k.CONSTRAINT_SCHEMA AND rc.CONSTRAINT_NAME=k.CONSTRAINT_NAME WHERE k.CONSTRAINT_SCHEMA=? AND k.TABLE_NAME=? AND k.REFERENCED_TABLE_NAME IS NOT NULL ORDER BY k.CONSTRAINT_NAME,k.ORDINAL_POSITION")){p.setString(1,s);p.setString(2,t);try(ResultSet r=p.executeQuery()){while(r.next())System.out.println("E|FK|"+esc(s)+"|"+esc(t)+"|"+esc(r.getString(1))+"|"+r.getInt(2)+"|"+esc(r.getString(3))+"|"+esc(r.getString(4))+"|"+esc(r.getString(5))+"|"+esc(r.getString(6))+"|"+esc(r.getString(7))+"|"+esc(r.getString(8)));}}
try(PreparedStatement p=c.prepareStatement("SELECT TRIGGER_NAME,ACTION_TIMING,EVENT_MANIPULATION,ACTION_STATEMENT FROM INFORMATION_SCHEMA.TRIGGERS WHERE TRIGGER_SCHEMA=? AND EVENT_OBJECT_TABLE=? ORDER BY TRIGGER_NAME")){p.setString(1,s);p.setString(2,t);try(ResultSet r=p.executeQuery()){while(r.next()){MessageDigest d=MessageDigest.getInstance("SHA-256");up(d,r.getString(4).replaceAll("\\s+"," ").trim());System.out.println("E|TRIGGER|"+esc(s)+"|"+esc(t)+"|"+esc(r.getString(1))+"|"+esc(r.getString(2))+"|"+esc(r.getString(3))+"|"+hx(d.digest()));}}}
if(s.equals(System.getenv("AOO_LOCAL_MYSQL_DATABASE"))){MessageDigest td=MessageDigest.getInstance("SHA-256");List<String> rh=new ArrayList<>();long n=0;try(Statement st=c.createStatement();ResultSet r=st.executeQuery("SELECT * FROM `"+t.replace("`","``")+"`")){ResultSetMetaData m=r.getMetaData();for(int i=1;i<=m.getColumnCount();i++)up(td,m.getColumnLabel(i)+":"+m.getColumnTypeName(i));while(r.next()){MessageDigest rd=MessageDigest.getInstance("SHA-256");for(int i=1;i<=m.getColumnCount();i++){byte[] b=r.getBytes(i);if(b==null)rd.update(new byte[]{-1,-1,-1,-1});else{rd.update((byte)(b.length>>>24));rd.update((byte)(b.length>>>16));rd.update((byte)(b.length>>>8));rd.update((byte)b.length);rd.update(b);}}rh.add(hx(rd.digest()));n++;}}catch(SQLException ignored){}Collections.sort(rh);for(String h:rh)up(td,h);System.out.println("E|DATA|"+esc(s)+"|"+esc(t)+"|"+n+"|"+hx(td.digest()));}}
String[][] mq={{"tables","SELECT TABLE_NAME,TABLE_TYPE,ENGINE,TABLE_COLLATION FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA=? ORDER BY TABLE_NAME"},{"columns","SELECT TABLE_NAME,COLUMN_NAME,ORDINAL_POSITION,COLUMN_TYPE,IS_NULLABLE,COLUMN_DEFAULT,EXTRA,GENERATION_EXPRESSION FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA=? ORDER BY TABLE_NAME,ORDINAL_POSITION"},{"indexes","SELECT TABLE_NAME,INDEX_NAME,NON_UNIQUE,SEQ_IN_INDEX,COLUMN_NAME,COLLATION,SUB_PART,NULLABLE,INDEX_TYPE,EXPRESSION FROM INFORMATION_SCHEMA.STATISTICS WHERE TABLE_SCHEMA=? ORDER BY TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX"},{"constraints","SELECT TABLE_NAME,CONSTRAINT_NAME,CONSTRAINT_TYPE FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=? ORDER BY TABLE_NAME,CONSTRAINT_NAME"},{"triggers","SELECT EVENT_OBJECT_TABLE,TRIGGER_NAME,ACTION_TIMING,EVENT_MANIPULATION,ACTION_STATEMENT FROM INFORMATION_SCHEMA.TRIGGERS WHERE TRIGGER_SCHEMA=? ORDER BY EVENT_OBJECT_TABLE,TRIGGER_NAME"},{"routines","SELECT ROUTINE_NAME,ROUTINE_TYPE,DATA_TYPE,DTD_IDENTIFIER,ROUTINE_DEFINITION FROM INFORMATION_SCHEMA.ROUTINES WHERE ROUTINE_SCHEMA=? ORDER BY ROUTINE_NAME"}};
for(String[] q:mq){MessageDigest d=MessageDigest.getInstance("SHA-256");long n=0;try(PreparedStatement p=c.prepareStatement(q[1])){p.setString(1,System.getenv("AOO_LOCAL_MYSQL_DATABASE"));try(ResultSet r=p.executeQuery()){ResultSetMetaData m=r.getMetaData();while(r.next()){n++;for(int i=1;i<=m.getColumnCount();i++)up(d,r.getString(i));}}}System.out.println("E|META|"+q[0]+"|"+n+"|"+hx(d.digest()));}
c.rollback();c.close();
/exit
'''
    process = subprocess.run(["jshell", "--class-path", str(CONNECTOR)], input=jshell, text=True, capture_output=True, env=env, check=True)
    lines = []
    for output in process.stdout.splitlines():
        marker = output.find("E|")
        if marker >= 0:
            lines.append(output[marker:])
    return parse_db_lines(lines)


def unescape(value: str) -> str:
    return value.replace("%0D", "\r").replace("%0A", "\n").replace("%7C", "|").replace("%25", "%")


def parse_db_lines(lines: list[str]) -> dict:
    result = {"tables": {}, "meta": {}}
    for line in lines:
        parts = [unescape(v) for v in line.split("|")]
        kind = parts[1]
        if kind == "META":
            result["meta"][parts[2]] = {"rows": int(parts[3]), "sha256": parts[4]}
            continue
        schema, table = parts[2], parts[3]
        entry = result["tables"].setdefault(f"{schema}.{table}", {"exists": False, "columns": {}, "indexes": {}, "checks": {}, "foreignKeys": {}, "triggers": {}, "data": None})
        if kind == "TABLE": entry["exists"] = parts[4] == "1"
        elif kind == "COLUMN": entry["columns"][parts[4]] = {"ordinal": int(parts[5]), "columnType": parts[6].lower(), "nullable": parts[7] == "YES", "default": parts[8] or None, "extra": parts[9]}
        elif kind == "INDEX": entry["indexes"].setdefault(parts[4], {"unique": parts[5] == "0", "columns": []})["columns"].append(parts[7])
        elif kind == "CHECK": entry["checks"][parts[4]] = {"expressionDigest": parts[5]}
        elif kind == "FK":
            fk = entry["foreignKeys"].setdefault(parts[4], {"columns": [], "referencedSchema": parts[7], "referencedTable": parts[8], "referencedColumns": [], "updateRule": parts[10], "deleteRule": parts[11]})
            fk["columns"].append(parts[6]); fk["referencedColumns"].append(parts[9])
        elif kind == "TRIGGER": entry["triggers"][parts[4]] = {"timing": parts[5], "event": parts[6], "bodyDigest": parts[7]}
        elif kind == "DATA": entry["data"] = {"rowCount": int(parts[4]), "sha256": parts[5]}
    return result


def evaluate(pred: dict, current: dict) -> dict:
    key = f'{pred["schema"]}.{pred["table"]}'
    table = current["tables"].get(key, {"exists": False, "columns": {}, "indexes": {}, "checks": {}, "foreignKeys": {}, "triggers": {}})
    kind = pred["kind"]
    actual = None
    if kind == "table": actual = {"exists": table["exists"]}; ok = table["exists"] == pred["exists"]
    elif kind == "column":
        actual = table["columns"].get(pred["name"]); expected_default = pred["default"].strip("'") if isinstance(pred["default"], str) else None
        ok = actual is not None and actual["columnType"] == pred["columnType"] and actual["nullable"] == pred["nullable"] and actual["default"] == expected_default
        if ok and "ordinal" in pred:
            ok = actual["ordinal"] == pred["ordinal"]
        if ok and pred.get("after"):
            previous = next((name for name, value in table["columns"].items() if value["ordinal"] == actual["ordinal"] - 1), None); ok = previous == pred["after"]
    elif kind == "index":
        actual = table["indexes"].get(pred["name"])
        ok = actual is None if not pred.get("exists", True) else actual == {"unique": pred["unique"], "columns": pred["columns"]}
    elif kind == "check": actual = table["checks"].get(pred["name"]); ok = actual == {"expressionDigest": pred["expressionDigest"]}
    elif kind == "foreignKey": actual = table["foreignKeys"].get(pred["name"]); ok = actual == {k: pred[k] for k in ("columns", "referencedSchema", "referencedTable", "referencedColumns", "updateRule", "deleteRule")}
    elif kind == "trigger": actual = table["triggers"].get(pred["name"]); ok = actual == {k: pred[k] for k in ("timing", "event", "bodyDigest")}
    else: actual, ok = None, False
    return {"expected": pred, "current": actual, "matches": ok}


def atomic_write(path: Path, payload: bytes, mode: int) -> None:
    temporary = path.with_suffix(path.suffix + ".tmp")
    with temporary.open("wb") as stream:
        stream.write(payload); stream.flush(); os.fsync(stream.fileno())
    os.chmod(temporary, mode); os.replace(temporary, path)


def main() -> None:
    required = ["AOO_LOCAL_MYSQL_HOST", "AOO_LOCAL_MYSQL_PORT", "AOO_LOCAL_MYSQL_DATABASE", "AOO_LOCAL_MYSQL_USER", "AOO_LOCAL_MYSQL_PASSWORD"]
    if any(not os.environ.get(name) for name in required):
        raise SystemExit("required local MySQL environment is absent")
    files = sorted(MIGRATIONS.glob("V*.sql"), key=lambda path: path.name)
    files = files[[path.name for path in files].index(BOUNDARY) + 1:]
    if len(files) != 38:
        raise SystemExit(f"expected 38 tail migrations, found {len(files)}")
    default_schema = os.environ["AOO_LOCAL_MYSQL_DATABASE"]
    rows = [parse_migration(path, default_schema) for path in files]
    objects = sorted({(item["schema"], item["table"]) for row in rows for item in row["affectedObjects"]})
    snapshot = db_snapshot(sorted({default_schema, *(schema for schema, _ in objects)}), objects)
    for ordinal, row in enumerate(rows, 1):
        row["ordinal"] = ordinal; row["dependsOn"] = None if ordinal == 1 else rows[ordinal - 2]["path"]
        evaluated = [evaluate(pred, snapshot) for pred in row.pop("expectedPredicates")]
        row["predicateResults"] = evaluated
        matched = sum(item["matches"] for item in evaluated)
        missing_table = any(item["expected"]["kind"] == "table" and not item["matches"] for item in evaluated)
        row["currentObjectStatus"] = "MISSING" if missing_table else ("COMPLETE" if matched == len(evaluated) else "PARTIAL")
        row["dmlAssessment"] = {"semanticEquivalence": "UNKNOWN", "reason": "Current canonical data fingerprint is reproducible, but desired post-migration semantics require clone execution.",
            "objects": [{**item, "current": snapshot["tables"].get(f'{item["schema"]}.{item["table"]}', {}).get("data")} for item in row.pop("dmlObjects")]}
    union_from_rows = sorted({f'{item["schema"]}.{item["table"]}' for row in rows for item in row["affectedObjects"]})
    union_from_inventory = sorted(snapshot["tables"])
    if union_from_rows != union_from_inventory:
        raise SystemExit("affected object union differs from inventory")
    diff = [result for row in rows for result in row["predicateResults"] if not result["matches"]]
    canonical_diff = json.dumps(diff, sort_keys=True, separators=(",", ":")).encode()
    now = datetime.now(timezone.utc).isoformat()
    common = {"schemaVersion": "aoo.db-drift-matrix.v2", "attempt": "db-drift-matrix-v5-r2", "generatedAtUtc": now,
              "sourceBoundary": {"installedThrough": "20261006.02", "historyRows": 157, "tailRows": 38, "readOnlyTransactionRolledBack": True}}
    matrix = {**common, "matrix": rows, "objectUnion": union_from_rows, "objectUnionCount": len(union_from_rows),
              "summary": {"rows": 38, "complete": sum(r["currentObjectStatus"] == "COMPLETE" for r in rows), "partial": sum(r["currentObjectStatus"] == "PARTIAL" for r in rows), "missing": sum(r["currentObjectStatus"] == "MISSING" for r in rows), "dmlSemanticEquivalence": "UNKNOWN"}}
    drift = {**common, "canonicalization": {"schema": "Expected predicates parsed from SQL and compared to ordered INFORMATION_SCHEMA metadata.", "data": "Row SHA-256 over ordinal length-framed values; sorted row hashes folded into SHA-256; no values emitted."},
             "fullCurrentSchemaSnapshot": snapshot["meta"], "affectedObjectInventory": snapshot["tables"],
             "desiredVsCurrentDiff": diff, "desiredVsCurrentDiffCount": len(diff), "desiredVsCurrentDiffSha256": sha256(canonical_diff),
             "objectUnion": union_from_inventory, "objectUnionCount": len(union_from_inventory),
             "claimLimit": "Current metadata predicates and aggregate data fingerprints only; no migration or desired DML state was executed."}
    EVIDENCE.mkdir(mode=0o700, parents=True, exist_ok=True)
    for filename, document in (("migration-matrix-v5-r1.json", matrix), ("schema-drift-v5-r1.json", drift)):
        payload = (json.dumps(document, indent=2, sort_keys=True) + "\n").encode()
        atomic_write(EVIDENCE / filename, payload, 0o600)
        sidecar = f"{sha256(payload)}  {filename}\n".encode()
        atomic_write(EVIDENCE / f"{filename}.sha256", sidecar, 0o600)


if __name__ == "__main__":
    main()
