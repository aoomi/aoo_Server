"""Compile exact proposed XML and compare against the reviewed migration. No activation."""
import hashlib
import json
import os
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
WORK = ROOT / "work/scratch/mahjong1000-identity-issuance-prep"
PROPOSAL = "01d61646c735fde39c09bb4657da420bb75457d308da725581b791da687005d8"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def checked(path, digest):
    data = path.read_bytes()
    if sha(data) != digest:
        raise ValueError("Digest mismatch: " + path.name)
    return data


def compile_registration(java_home, classpath, destination):
    request = json.loads(checked(WORK / "registration-proposal.json", PROPOSAL))
    prior = json.loads(checked(WORK / request["compilationFile"], request["compilationSha256"]))
    revision = json.loads(checked(WORK/"provider-revision-2/review.json",
        "9cbf9fe3b1a44e47a1f1773910e322cef06064bf7f60c531b257a56c742a087a"))
    if revision["priorArtifactSha256"] != request["candidateArtifactSha256"]:
        raise ValueError("Previous provider mismatch")
    checked(ROOT / revision["artifact"], revision["artifactSha256"])
    checked(ROOT / "Server/release-input/runtime-metadata-chengdu-xml-joint-20261210.json", request["baselineSha256"])
    destination.mkdir(exist_ok=False)
    xml = destination / "xml"
    xml.mkdir()
    source = None
    for filename, digest in request["baselineXml"].items():
        path = ROOT / filename
        data = checked(path, digest)
        if path.name == "chessGame_1_allgame.xml":
            source = path.parent
            for key, old, new in (("gameId",1001,1000), ("gameCode","chengdu1001","mahjong1000"),
                    ("playVersion","chengdu1001-v1.0.0","mahjong1000-v1.0.0"),
                    ("releaseId",1003026121001,request["proposed"]["releaseId"]),
                    ("indexGeneration",2026121001,request["proposed"]["indexGeneration"])):
                needle = f'{key}="{old}"'.encode()
                if data.count(needle) != 1:
                    raise ValueError("Ambiguous source " + key)
                data = data.replace(needle, f'{key}="{new}"'.encode())
        (xml / path.name).write_bytes(data)
    output = destination / "compiled.json"
    with tempfile.TemporaryDirectory(dir=destination) as temp:
        subprocess.run([str(java_home/"bin/javac"), "-proc:none", "-cp", classpath, "-d", temp,
                        str(Path(__file__).with_name("CompileChengduXml.java"))], check=True)
        subprocess.run([str(java_home/"bin/java"), "-cp", temp+os.pathsep+classpath,
                        "com.aoo.bcg.lobby.CompileChengduXml", str(source), str(xml), str(output)], check=True)
    data = json.loads(output.read_bytes())
    if data != {key: prior[key] for key in ("old","candidate")}:
        raise ValueError("Production compilation differs from reviewed result")
    report = dict(proposalSha256=PROPOSAL, compiledSha256=sha(output.read_bytes()),
                  sourceHash=data["candidate"]["sourceHash"], activationAllowed=False,
                  xml={p.name:sha(p.read_bytes()) for p in sorted(xml.iterdir())})
    (destination / "review.json").write_text(json.dumps(report,indent=2)+"\n")


if __name__ == "__main__":
    import sys
    compile_registration(Path(sys.argv[1]), sys.argv[2], Path(sys.argv[3]).resolve())
