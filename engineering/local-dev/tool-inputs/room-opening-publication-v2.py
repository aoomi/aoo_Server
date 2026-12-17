#!/usr/bin/env python3
"""Reviewed local-room-opening v2 candidate. Does not start, stop or configure services.

Input 1 is the only new-play roster. Compiler receipts confirm implementation,
rule bundles and prices; they are generated evidence, never a second roster.
Output is either an unsigned request or a verified *staged* local-only receipt.
The fixed original32 canonical projection is neither extended nor rewritten here.
"""
import argparse
import hashlib
import json
import os
import re
import stat
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET
from pathlib import Path

REQUEST = 'AOO_LOCAL_ROOM_OPENING_REQUEST_V2'
ISSUED = 'AOO_LOCAL_ROOM_OPENING_ISSUANCE_V2'
POLICY = 'AOO_LOCAL_ROOM_OPENING_TRUST_V2'
COMPILER = 'AOO_LOCAL_ROOM_OPENING_COMPILER_RECEIPT_V2'
BASE32_SHA = 'd96312208aec77f30eea336213729529807ca4cfa959c4fd8f12745f071069b7'
MIRROR_SHA = '31d04c18a734620a7c80320bb517022ca65d243a512c3423b93247e7d56e6199'
PILOT = (1004, 'mianning1004', 'mianning1004-v1.0.0', 'CN-51-34-33')
HEX = re.compile(r'[0-9a-f]{64}\Z')
LIMIT = 2_000_000

class Refused(ValueError):
    pass

def require(ok, reason):
    if not ok:
        raise Refused(reason)

def read(path):
    path = Path(path)
    flags = os.O_RDONLY | getattr(os, 'O_NOFOLLOW', 0)
    with os.fdopen(os.open(path, flags), 'rb') as file:
        mode = os.fstat(file.fileno())
        require(stat.S_ISREG(mode.st_mode) and mode.st_size <= LIMIT, 'UNSAFE_INPUT')
        data = file.read(LIMIT + 1)
        require(len(data) <= LIMIT, 'INPUT_TOO_LARGE')
        return data

def sha(value):
    return hashlib.sha256(value).hexdigest()

def canonical(value):
    return (json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False) + '\n').encode()

def parse(raw):
    def object_pairs(pairs):
        result = {}
        for key, value in pairs:
            require(key not in result, 'DUPLICATE_JSON_KEY')
            result[key] = value
        return result
    return json.loads(raw, object_pairs_hook=object_pairs,
                      parse_constant=lambda literal: (_ for _ in ()).throw(Refused('BAD_JSON_LITERAL')))

def xml(raw, filename):
    require(not re.search(br'<!DOCTYPE|<!ENTITY', raw, re.I), 'DTD_OR_ENTITY_FORBIDDEN ' + filename)
    root = ET.fromstring(raw)
    require(root.tag == 'objects', 'WRONG_XML_ROOT ' + filename)
    return root

def table(source, prefix, value):
    require(isinstance(value, str) and re.fullmatch(r'[0-9]{4}', value), 'INVALID_TABLE_REFERENCE ' + prefix)
    result = [p for p in source.iterdir() if re.fullmatch(re.escape(prefix) + '_' + value + r'(?:_[A-Za-z0-9_-]+)?\.xml', p.name)]
    require(len(result) == 1, 'TABLE_MISSING_OR_AMBIGUOUS ' + prefix + '_' + value)
    path = result[0]
    raw = read(path)
    xml(raw, path.name)
    return path.name, raw

def base_rows(manifest_file, mirror_file):
    raw = read(manifest_file)
    require(sha(raw) == BASE32_SHA and sha(read(mirror_file)) == MIRROR_SHA, 'ORIGINAL_TRUST_SNAPSHOT_WAS_CHANGED')
    base = parse(raw)
    require(base.get('manifestStatus') == 'SIGNED_CANONICAL_INPUT' and base.get('consumable') is True, 'ORIGINAL_RELEASE_INVALID')
    rows = {row['gameId']:row for row in base['rows']}
    require(len(base['rows']) == len(rows) == 32, 'ORIGINAL_MEMBERSHIP_DRIFT')
    return rows

def identity(row):
    return (int(row['gameId']), row['gameCode'], row['playVersion'], row['classificationRegionCode'])

def correct_hash(value):
    return isinstance(value, str) and HEX.fullmatch(value) is not None

def artifact_digest(path, declared):
    require(correct_hash(declared), 'BAD_COMPILER_ARTIFACT_SHA')
    fd=os.open(path,os.O_RDONLY|getattr(os,'O_NOFOLLOW',0))
    with os.fdopen(fd,'rb') as file:
        info=os.fstat(file.fileno());require(stat.S_ISREG(info.st_mode) and info.st_size <= 256*1024*1024,'COMPILER_ARTIFACT_UNSAFE')
        value=hashlib.sha256()
        while chunk:=file.read(1024*1024):
            value.update(chunk)
        require(value.hexdigest()==declared and os.fstat(file.fileno()).st_mtime_ns==info.st_mtime_ns,'COMPILER_ARTIFACT_BYTES_CHANGED')

def fees_from(content):
    keys = {}
    for element in xml(content, 'room-card'):
        if element.tag != 'sample':
            continue
        raw = element.get('key', '')
        require(re.fullmatch(r'[0-9]{3,4}', raw) is not None and raw.lstrip('0') not in keys, 'BAD_OR_DUPLICATE_FEE_KEY')
        amount = element.get('roomCardNum', '')
        require(re.fullmatch(r'[0-9]+', amount) is not None, 'BAD_FEE_AMOUNT')
        keys[raw.lstrip('0')] = int(amount)
    return keys

def prepare(source, originals, mirror, evidence=None, artifact_root=None):
    source = Path(source).resolve()
    base = base_rows(originals, mirror)
    master = read(source / 'chessGame_1_allgame.xml')
    root = xml(master, 'chessGame_1_allgame.xml')
    require(root.get('activation') != 'disabled', 'DRAFT_ALLGAME_IS_NOT_THE_LIVE_SOURCE')
    seen_keys, seen_sids, game_ids, game_codes = set(), set(), set(), set()
    requested, rejected = [], []
    proofs = {} if evidence is None else parse(read(evidence))
    if evidence is not None:
        require(proofs.get('kind') == COMPILER and proofs.get('inputOneSha256') == sha(master), 'COMPILER_EVIDENCE_NOT_FOR_THIS_1_TABLE')
        require(artifact_root is not None, 'COMPILER_ARTIFACT_DIRECTORY_REQUIRED')
        artifact_root = Path(artifact_root).resolve()
    by_id = {}
    for fact in proofs.get('rows', []):
        require(type(fact.get('gameId')) is int and fact['gameId'] not in by_id, 'DUPLICATE_COMPILED_PROVIDER_FACT')
        by_id[fact['gameId']] = fact
    for e in root:
        require(e.tag == 'sample', 'UNKNOWN_ALLGAME_ROW')
        row = e.attrib
        sid, key = row.get('sid'), row.get('key')
        require(sid and key and sid not in seen_sids and key not in seen_keys, 'DUPLICATE_OR_MISSING_1_TABLE_ID')
        seen_sids.add(sid);seen_keys.add(key)
        if row.get('isActive') != '1':
            continue
        gid, code, play, region = identity(row)
        require(gid not in game_ids and code not in game_codes, 'DUPLICATE_ACTIVE_IDENTITY')
        game_ids.add(gid);game_codes.add(code)
        if gid in base:
            old = base[gid]
            require((code, play, region, row.get('familyCode')) == (old['gameCode'], old['playVersion'], old['regionCode'], old['family']),
                    'ORIGINAL_32_IDENTITY_CANNOT_BE_REMAPPED')
            continue
        if (gid, code, play, region) != PILOT:
            rejected.append({'gameId': gid, 'playVersion': play, 'reason': 'OUTSIDE_APPROVED_PILOT_NOT_ADMITTED'})
            continue
        require(not {'releaseId','indexGeneration','bundleHash','endpoint','runtimeTrust'}.intersection(row),
                'MANUAL_ISSUANCE_FIELDS_FORBIDDEN_IN_1_TABLE')
        facts = by_id.get(gid)
        if facts is None:
            rejected.append({'gameId': gid, 'playVersion': play, 'reason': 'COMPILED_PROVIDER_EVIDENCE_NOT_AVAILABLE'})
            continue
        require(identity(facts) == PILOT and facts.get('clientRuntimeEntry') == 'mahjong-catalog-common', 'BINDING_NOT_THE_REGISTERED_PROVIDER')
        require(facts.get('dispatch') == 'mahjong.mianning1004.dispatch' and facts.get('statePush') == 'common.room.state_push',
                'COMPILER_PROTOCOL_EVIDENCE_INVALID')
        require(facts.get('roomFlow') == 'LOCAL_TEST_ONLY' and correct_hash(facts.get('normalizedSourceHash')), 'COMPILER_SCOPE_OR_SOURCE_INVALID')
        bound = {}
        def include(prefix, number):
            filename, raw = table(source, prefix, number)
            bound[filename] = sha(raw)
            return raw
        require(row.get('commonRuleTable') == '5000', 'SHARED_5000_REQUIRED')
        include('chessRule','5000');include('chessRule',row['ruleDefinitionTable']); include('chessAreaRule',row['ruleTable'])
        charge = fees_from(include('chessRoomCardCost',row['roomCardTable']))
        require(bound == facts.get('inputFileDigests'), 'COMPILER_DID_NOT_USE_CURRENT_TABLE_SNAPSHOT')
        playable = facts.get('playablePairs')
        require(isinstance(playable,list) and sorted(playable) == [[2,8],[2,12],[2,16]], 'COMPILER_PLAYER_ROUND_CONTRACT_MISMATCH')
        quote = {str(rounds): charge.get(str(100*players+rounds)) for players,rounds in playable}
        require(None not in quote.values() and quote == facts.get('roomCardQuoteByRound'), 'MISSING_OR_MISMATCHED_ROOM_CARD_PRICE')
        for key in ('providerArtifact','clientRuntimeArtifact'):
            artifact = facts.get(key) or {}
            name = artifact.get('basename','')
            require(re.fullmatch(r'[A-Za-z0-9_.-]+', name) is not None and name not in ('.','..'), 'UNSAFE_COMPILER_ARTIFACT_NAME')
            artifact_digest(artifact_root/name, artifact.get('sha256'))
        requested.append({'gameId':gid,'gameCode':code,'playVersion':play,'classificationRegionCode':region,
                          'clientRuntimeEntry':facts['clientRuntimeEntry'],'dispatch':facts['dispatch'],'statePush':facts['statePush'],
                          'normalizedSourceHash':facts['normalizedSourceHash'],'inputFileDigests':bound,'roomCardQuoteByRound':quote,
                          'providerArtifact':facts['providerArtifact'],'clientRuntimeArtifact':facts['clientRuntimeArtifact'],
                          'availability':'LOCAL_TEST_ACCOUNTS_ONLY'})
    return {'kind':REQUEST,'status':'PENDING_APPROVED_ISSUER_NOT_CONSUMABLE','baseCanonicalSha256':BASE32_SHA,
            'baseLocalMirrorSha256':MIRROR_SHA,'inputOneSha256':sha(master),'requested':requested,'rejected':rejected}

def protected_file(path):
    info = path.lstat()
    require(info.st_uid in (0,os.getuid()) and stat.S_ISREG(info.st_mode) and not info.st_mode & 0o022, 'ISSUER_TRUST_PATH_NOT_PROTECTED')
    return read(path)

def installed_issuer(server):
    directory=Path(server)/'config'/'room-opening-v2-trust'
    require(directory.is_dir() and not directory.is_symlink(), 'NO_APPROVED_LOCAL_V2_ISSUER_INSTALLED')
    info=directory.stat()
    require(info.st_uid in (0,os.getuid()) and not info.st_mode & 0o022, 'ISSUER_TRUST_DIRECTORY_NOT_PROTECTED')
    policy=parse(protected_file(directory/'policy.json'))
    require(policy.get('purpose') == POLICY and policy.get('scope') == 'LOCAL_TEST_ACCOUNTS_ONLY' and policy.get('algorithm') == 'ES256-DER',
            'ISSUER_PURPOSE_OR_ALGORITHM_WRONG')
    authority=directory/'issuer-public.pem'
    require(sha(protected_file(authority)) == policy.get('publicKeySha256'), 'INSTALLED_LOCAL_PUBLIC_KEY_PIN_MISMATCH')
    p=subprocess.run(['/usr/bin/openssl','pkey','-pubin','-in',str(authority),'-text','-noout'],
                     capture_output=True,timeout=5,check=True)
    require(b'prime256v1' in p.stdout or b'P-256' in p.stdout, 'WRONG_LOCAL_V2_PUBLIC_KEY_CURVE')
    return policy, authority

def verify_issued(server, request_path, manifest_path, signature, now=None):
    policy, authority=installed_issuer(server)
    req_raw=read(request_path);req=parse(req_raw); raw=read(manifest_path);manifest=parse(raw); detached=read(signature)
    require(canonical(req)==req_raw and canonical(manifest)==raw and len(detached)<256,'NOT_CANONICAL_LOCAL_V2_BYTES')
    require(req.get('kind')==REQUEST and req.get('status')=='PENDING_APPROVED_ISSUER_NOT_CONSUMABLE' and
            req.get('baseCanonicalSha256')==BASE32_SHA and req.get('baseLocalMirrorSha256')==MIRROR_SHA,
            'WRONG_REQUEST_PURPOSE_OR_ORIGINAL_ISSUER')
    require(manifest.get('kind')==ISSUED and manifest.get('scope')=='LOCAL_TEST_ACCOUNTS_ONLY' and
            manifest.get('issuer')==policy.get('issuer') and manifest.get('requestSha256')==sha(req_raw) and
            manifest.get('baseCanonicalSha256')==BASE32_SHA,'ISSUED_RECEIPT_NOT_FOR_APPROVED_REQUEST')
    now=int(time.time()) if now is None else now
    before,until=manifest.get('issuedAt'),manifest.get('expiresAt')
    require(type(before) is int and type(until) is int and before<=now<until and 0<until-before<=1800,'LOCAL_V2_LEASE_NOT_CURRENT')
    require(type(manifest.get('generation')) is int and manifest['generation']>=1,'BAD_LOCAL_V2_GENERATION')
    requested=req.get('requested')
    require(isinstance(requested,list) and len(requested)==1 and identity(requested[0])==PILOT and
            requested[0].get('availability')=='LOCAL_TEST_ACCOUNTS_ONLY','REQUIRES_EXACT_APPROVED_SINGLE_PROVIDER')
    issued=manifest.get('rows')
    require(isinstance(issued,list) and len(issued)==1,'WRONG_EMITTED_MEMBERSHIP')
    try:
        base={k:v for k,v in issued[0].items() if k not in ('releaseId','indexGeneration')}
        require(base==requested[0] and all(type(issued[0].get(k)) is int and 0<issued[0][k]<2**53 for k in ('releaseId','indexGeneration')),
            'ISSUER_CHANGED_PLAY_BINDING_OR_INVALID_IDS')
        canonical_manifest=Path(server)/'release-input/runtime-metadata-chengdu-xml-joint-20261210.json'
        old_mirror=Path(server)/'modules/infrastructure/Bootstrap/src/local-mirror/resources/runtime-metadata-local-mirror-manifest.json'
        originals=base_rows(canonical_manifest,old_mirror)
        for key in ('releaseId','indexGeneration'):
            require(issued[0][key] not in {row[key] for row in originals.values()},'LOCAL_V2_ID_COLLIDES_WITH_ORIGINAL32')
    except (AttributeError, TypeError):
        raise Refused('BAD_SIGNED_RUNTIME_BINDING')
    # Verify immutable private copies of the already-read bytes, not path contents checked at different times.
    with tempfile.TemporaryDirectory(prefix='aoo-local-v2-verify-') as temp:
        t=Path(temp)
        (t/'claims').write_bytes(raw);(t/'sig').write_bytes(detached)
        public=protected_file(authority)
        require(sha(public)==policy['publicKeySha256'],'LOCAL_V2_PUBLIC_KEY_CHANGED_WHILE_VERIFYING')
        (t/'pub').write_bytes(public)
        p=subprocess.run(['/usr/bin/openssl','dgst','-sha256','-verify',str(t/'pub'),'-signature',str(t/'sig'),str(t/'claims')],
                         capture_output=True,timeout=5)
        require(p.returncode==0,'LOCAL_V2_ISSUER_SIGNATURE_REJECTED')
    return manifest

def write_once(path, raw):
    path=Path(path)
    fd=os.open(path,os.O_WRONLY|os.O_CREAT|os.O_EXCL|getattr(os,'O_NOFOLLOW',0),0o600)
    with os.fdopen(fd,'wb') as file:
        file.write(raw);file.flush();os.fsync(file.fileno())

def compare_and_stage(current_pointer, expectation, candidate, candidate_health):
    """Pure, auditable decision; caller must already hold exclusive publisher lock.

    This tool never swaps a running service; a separately wired local launcher
    completes ready checks, swaps its pointer and drains the preceding runtime.
    """
    require(current_pointer==expectation,'PUBLICATION_POINTER_CAS_MISMATCH')
    require(candidate.get('scope')=='LOCAL_TEST_ACCOUNTS_ONLY' and candidate_health.get('scope')=='LOCAL_TEST_ACCOUNTS_ONLY'
            and candidate_health.get('status')=='READY' and candidate_health.get('verifiedManifestSha256')==sha(canonical(candidate))
            and candidate_health.get('generation')==candidate['generation']
            and candidate_health.get('baseCanonicalSha256')==BASE32_SHA,
            'PUBLICATION_READY_PROOF_MISMATCH')
    require(candidate['generation'] > current_pointer.get('generation',0),'PUBLICATION_GENERATION_MUST_INCREASE')
    return {'generation':candidate['generation'],'manifestSha256':sha(canonical(candidate)),
            'status':'STAGING_CANDIDATE_READY_NOT_ACTIVE','retainExistingRoomLocks':True}

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--server',type=Path,required=True)
    sub=p.add_subparsers(dest='command',required=True)
    t=sub.add_parser('prepare');t.add_argument('--xml',type=Path);t.add_argument('--compiler-receipt',type=Path);t.add_argument('--artifacts',type=Path);t.add_argument('--output',type=Path,required=True)
    v=sub.add_parser('verify');v.add_argument('--request',type=Path,required=True);v.add_argument('--manifest',type=Path,required=True);v.add_argument('--signature',type=Path,required=True)
    a=p.parse_args();r=a.server.resolve()
    if a.command=='verify':
        manifest=verify_issued(r,a.request,a.manifest,a.signature)
        print(canonical({'verifiedLocalV2':True,'generation':manifest['generation'],'active':False}).decode(),end='')
    else:
        canonical_manifest=r/'release-input'/'runtime-metadata-chengdu-xml-joint-20261210.json'
        mirror=r/'modules/infrastructure/Bootstrap/src/local-mirror/resources/runtime-metadata-local-mirror-manifest.json'
        packet=prepare(a.xml or r/'config/xml',canonical_manifest,mirror,a.compiler_receipt,a.artifacts)
        output=a.output.parent.resolve()
        require(output.is_relative_to(r/'work/local-room-opening-v2-candidate') or
                (output.parent==Path('/tmp').resolve() and output.name.startswith('aoo-room-opening-v2-')),
                'OUTPUT_MUST_BE_IN_DEDICATED_REVIEW_OR_TMP_DIRECTORY')
        require(not a.output.exists(),'REQUEST_ALREADY_EXISTS')
        write_once(a.output,canonical(packet))
        print(canonical({'prepared':len(packet['requested']),'rejected':packet['rejected'],'active':False}).decode(),end='')

if __name__=='__main__':
    try:
        main()
    except (Refused, OSError, KeyError, ValueError, subprocess.SubprocessError) as problem:
        raise SystemExit('ROOM_OPENING_V2_REFUSED '+str(problem))
