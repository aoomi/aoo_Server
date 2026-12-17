#!/usr/bin/env python3
"""Review the local 5100 publication chain. Does not restart, deploy or swap any active pointer."""
from contextlib import contextmanager
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import stat
import subprocess
import sys
import tempfile
from xml.etree import ElementTree as ET

SCHEMA = 'AOO_LOCAL_5100_GATE_V1'
APPROVAL = 'AOO_LOCAL_5100_APPROVED_HANDOFF_V1'
SCOPE = 'LOCAL_ISOLATED_TEST_ACCOUNTS_ONLY'
MASTER = 'chessGame_1_allgame.xml'
RULES = 'chessRule_5100_mahjong.xml'
ISSUER = 'engineering/release/issue-current-identity-metadata.py'
CURRENT = 'release-input/current32/shared5100-local/approval-set.json'
HEX = re.compile(r'[0-9a-f]{64}\Z')
FILE_KEYS = ('gameId', 'gameCode', 'playVersion', 'regionCode', 'sourceHash', 'releaseId', 'indexGeneration')
LIMIT = 8 * 1024 * 1024


class Refused(Exception):
    pass


def require(condition, code):
    if not condition:
        raise Refused(code)


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def checked_hash(value):
    return isinstance(value, str) and HEX.fullmatch(value) is not None


def read(path, missing='INPUT_MISSING', protected=False):
    try:
        fd = os.open(path, os.O_RDONLY | getattr(os, 'O_NOFOLLOW', 0) | os.O_NONBLOCK)
    except OSError:
        raise Refused(missing) from None
    with os.fdopen(fd, 'rb') as data:
        st = os.fstat(data.fileno())
        require(stat.S_ISREG(st.st_mode) and 0 < st.st_size <= LIMIT, 'INVALID_INPUT_SIZE')
        if protected:
            require(st.st_uid in (0, os.getuid()) and not st.st_mode & 0o022, 'UNPROTECTED_RELEASE_INPUT')
        raw = data.read(LIMIT+1)
        require(0 < len(raw) <= LIMIT, 'INVALID_INPUT_SIZE')
        return raw


def parse(raw):
    def pairs(items):
        data = {}
        for key, value in items:
            require(key not in data, 'REPEATED_JSON_FIELD')
            data[key] = value
        return data
    def invalid(_):
        raise Refused('INVALID_JSON_NUMBER')
    try:
        result = json.loads(raw, object_pairs_hook=pairs, parse_constant=invalid)
        require(isinstance(result, dict), 'INVALID_JSON_OBJECT')
        return result
    except (UnicodeError, ValueError):
        raise Refused('INVALID_JSON') from None


def xml(raw):
    require(b'<!DOCTYPE' not in raw.upper() and b'<!ENTITY' not in raw.upper(), 'XML_EXTERNAL_ENTITIES_FORBIDDEN')
    try:
        tree = ET.fromstring(raw)
    except ET.ParseError:
        raise Refused('INVALID_XML') from None
    require(tree.tag == 'objects', 'UNEXPECTED_XML_TABLE')
    return tree


def xml_file(root, prefix, number):
    count = int(number)
    files = [path for path in root.glob(f'{prefix}_{count}*.xml')
             if re.fullmatch(fr'{prefix}_{count}(?:_[^/]+)?\.xml', path.name)]
    require(len(files) == 1, 'MISSING_OR_AMBIGUOUS_XML_TABLE')
    return files[0]


def source(root):
    master = read(root / MASTER, 'MASTER_TABLE_MISSING')
    candidates = [r for r in xml(master) if r.tag == 'sample' and r.get('isActive') == '1'
                  and r.get('categoryCode') == 'MAHJONG' and r.get('ruleDefinitionTable') == '5100']
    require(bool(candidates), 'NO_ACTIVE_5100_CONSUMER')
    consumers, inputs = {}, {MASTER: sha(master)}
    rules = read(root / RULES, 'SHARED_5100_MISSING')
    inputs[RULES] = sha(rules)
    rule_rows = list(xml(rules))
    require(all(r.tag == 'sample' and re.fullmatch(r'5100[0-9]{4}', r.get('key',''))
                and r.get('key') == r.get('sid') for r in rule_rows), 'INVALID_5100_RULE_ID')
    by_key = {r.get('key'): r for r in rule_rows}
    require(len(by_key) == len(rule_rows), 'DUPLICATE_5100_RULE')
    policy = by_key.get('51001003')
    fallback = by_key.get('51001001')
    require(policy is not None and fallback is not None and policy.get('runtimeType') == '1'
            and policy.get('array') == '2' and policy.get('requiresDeckSuitCount') == '3'
            and policy.get('onInsufficientSuitsRuleId') == '51001001'
            and fallback.get('runtimeType') == '1' and fallback.get('array') == '0',
            'SHARED_5100_DINGQUE_CONTRACT_NOT_PRESENT')
    for r in candidates:
        row = r.attrib
        require(row.get('commonRuleTable') == '5000', 'COMMON_5000_MISSING')
        for prefix,key in (('chessRule','commonRuleTable'), ('chessAreaRule','ruleTable'),
                           ('chessRoomCardCost','roomCardTable')):
            path = xml_file(root,prefix,row[key])
            raw = read(path)
            tree = xml(raw)
            inputs[path.name] = sha(raw)
            if prefix == 'chessAreaRule':
                refs = {rid for group in tree for rid in group.get('rule','').split('|') if rid.startswith('5100')}
                require(bool(refs) and not refs.difference(by_key), 'REGION_HAS_DANGLING_5100_RULE')
        identity = {'gameId':int(row['gameId']), 'gameCode':row['gameCode'],
                    'playVersion':row['playVersion'], 'regionCode':row['classificationRegionCode']}
        require(identity['gameId'] not in consumers, 'DUPLICATE_5100_CONSUMER')
        consumers[identity['gameId']] = identity
    return {'inputDigests':inputs,'consumers':list(consumers.values())}


def binding(row):
    out = {key:row.get(key) for key in FILE_KEYS}
    require(type(out['gameId']) is int and out['gameId']>0 and
            all(isinstance(out[x], str) and re.fullmatch(r'[A-Za-z0-9_.:-]{1,100}', out[x])
                for x in ('gameCode','playVersion','regionCode')) and checked_hash(out['sourceHash']) and
            all(type(out[x]) is int and 0 < out[x] < 2**53 for x in ('releaseId','indexGeneration')), 'INVALID_FULL_ROOM_BINDING')
    return out


def by_game(rows):
    require(isinstance(rows,list), 'MISSING_CONSUMER_BINDINGS')
    records = [binding(row) for row in rows]
    result = {row['gameId']: row for row in records}
    require(len(result) == len(records), 'DUPLICATE_CONSUMER_BINDING')
    return result


def beneath(root, name):
    require(isinstance(name,str) and bool(name) and not Path(name).is_absolute() and
            '..' not in Path(name).parts, 'RELEASE_PATH_OUTSIDE_SCOPE')
    path = root / name
    real = path.resolve()
    require(real == path and real.is_relative_to(root), 'RELEASE_PATH_OUTSIDE_SCOPE')
    return path


def pinned(root, ref, missing):
    require(isinstance(ref,dict) and set(ref) == {'path','sha256'} and checked_hash(ref['sha256']),
            'MISSING_APPROVED_RELEASE_REFERENCE')
    path = beneath(root, ref['path'])
    require(sha(read(path,missing,protected=True)) == ref['sha256'], 'APPROVED_RELEASE_BYTES_CHANGED')
    return path


def installed(server):
    # No CLI switch for authority paths, hash roots, or external scripts.
    # The deployment authority is the project's existing current32 handoff, not a new signer.
    try:
        path = beneath(server,CURRENT)
        raw = read(path,'CURRENT32_5100_APPROVAL_NOT_INSTALLED',protected=True)
    except Refused:
        raise
    value = parse(raw)
    require(value.get('kind') == APPROVAL and value.get('scope') == SCOPE, 'INVALID_CURRENT32_5100_APPROVAL_SCOPE')
    root = Path(value.get('isolatedRoot',''))
    require(root.is_absolute() and root == root.resolve() and root.parent == Path('/tmp').resolve()
            and root.name.startswith('aoo-room-5100-'), 'RELEASE_WORKSPACE_NOT_ISOLATED')
    for directory in (path.parent, root):
        try:
            st = directory.stat()
        except OSError:
            raise Refused('ISOLATED_RELEASE_WORKSPACE_MISSING') from None
        require(stat.S_ISDIR(st.st_mode) and st.st_uid in (0, os.getuid())
                and not st.st_mode & 0o022, 'UNPROTECTED_RELEASE_DIRECTORY')
    return value, root


def invoke(command, stage, payload=None):
    try:
        result = subprocess.run(command, input=payload, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                env={'PATH':'/usr/bin:/bin:/opt/homebrew/bin:/usr/local/bin','LANG':'en_US.UTF-8'},
                                timeout=45, check=False)
    except (OSError, subprocess.SubprocessError):
        raise Refused(stage + '_NOT_AVAILABLE') from None
    require(result.returncode == 0 and 0 < len(result.stdout) <= LIMIT, stage + '_REJECTED')
    return parse(result.stdout)


def issuer(server, root, approval, run_id):
    packet = pinned(root,approval.get('issuerPacket'),'CURRENT32_ISSUER_PACKET_MISSING')
    contract = parse(read(packet,protected=True))
    require(contract.get('mode') == 'ISSUE_CURRENT32', 'UNSIGNED_PREPARATION_IS_NOT_ISSUANCE')
    tool = beneath(server,ISSUER)
    require(checked_hash(approval.get('issuerToolSha256')) and
            sha(read(tool,protected=True)) == approval['issuerToolSha256'],'CURRENT32_ISSUER_TOOL_NOT_APPROVED')
    authority=pinned(root,contract.get('materials',{}).get('identityAuthority'),
                     'SCOPED_CURRENT32_XML_IDENTITY_AUTHORITY_MISSING')
    require(parse(read(authority,protected=True)).get('rows') is not None,
            'SCOPED_CURRENT32_XML_IDENTITY_AUTHORITY_MISSING')
    evidence = beneath(root,'docs/05-当前状态/evidence')
    require(evidence.is_dir(), 'ISSUER_EVIDENCE_DIRECTORY_MISSING')
    output = evidence / (run_id + '.json')
    result = invoke([sys.executable,str(tool),'--project-root',str(root),'--input',str(packet),
                     '--input-sha256',approval['issuerPacket']['sha256'],'--output',str(output)],'CURRENT32_ISSUER')
    raw = read(output, 'ISSUER_RECEIPT_MISSING', protected=True)
    issued = parse(raw)
    require(result.get('ok') is True and result.get('outputSha256') == sha(raw)
            and issued.get('kind') == 'current32-source-issuance' and issued.get('activationAllowed') is False
            and issued.get('sourceOnly') is True and issued.get('literalRegistration') is not None,
            'NOT_ACTUAL_CURRENT32_SOURCE_ISSUANCE')
    return issued


def verify_projection(issued, source_info, compiled, old):
    manifest = issued.get('runtimeManifest',{})
    target = by_game(manifest.get('rows'))
    require(manifest.get('manifestStatus') == 'SIGNED_CANONICAL_INPUT' and manifest.get('consumable') is True
            and len(target) == 32, 'CURRENT32_MANIFEST_NOT_CONSUMABLE')
    signed_sha = issued.get('runtimeManifestSha256')
    serialized = (json.dumps(manifest, ensure_ascii=False, sort_keys=True, indent=2)+'\n').encode()
    require(checked_hash(signed_sha) and sha(serialized)==signed_sha,'CURRENT32_MANIFEST_BYTES_CHANGED')
    consumers={row['gameId']:row for row in source_info['consumers']}
    basis=by_game(old.get('current32Bindings'))
    require(target.keys() == basis.keys() and consumers.keys() <= target.keys(), 'CURRENT32_MEMBERSHIP_CHANGED')
    for id,row in target.items():
        require(all(row[field]==basis[id][field] for field in FILE_KEYS[:4]),'PUBLICATION_MUTATES_PLAY_IDENTITY')
        if id not in consumers:
            require(row==basis[id], 'PUBLICATION_CHANGES_OUTSIDE_5100')
    for id,identity in consumers.items():
        row=target[id]
        require(all(row[k]==v for k,v in identity.items()) and row['sourceHash'] == compiled[id]
                and row['sourceHash'] != basis[id]['sourceHash'], 'ISSUED_SOURCE_DOES_NOT_MATCH_ACTUAL_CONSUMER')
        require(all(row[k]!=basis[id][k] for k in ('releaseId','indexGeneration')), 'REISSUE_REUSES_OLD_ROOM_LOCK')
    return {id:target[id] for id in consumers},signed_sha


def validate_compiled(preflight, probe):
    require(probe.get('inputDigests') == preflight['inputDigests'], 'CONSUMER_USED_DIFFERENT_XML_BYTES')
    maps = []
    for service in ('hall','gateway'):
        stage=probe.get(service,{})
        require(stage.get('kind') == 'JAVA_XML_CONSUMER' and checked_hash(stage.get('artifactSha256')),
                'REAL_CONSUMER_COMPILE_PROOF_MISSING')
        rows=stage.get('sourceHashes',{})
        require(set(rows) == {str(row['gameId']) for row in preflight['consumers']}
                and all(checked_hash(value) for value in rows.values()), 'NORMALIZED_CONSUMER_HASHES_MISSING')
        maps.append({int(k):v for k,v in rows.items()})
    require(maps[0] == maps[1],'HALL_GATEWAY_NORMALIZED_DIGEST_MISMATCH')
    return maps[0]


def verify_active(snapshot, targets, manifest_sha):
    require(snapshot.get('isolated') is True and snapshot.get('activeReadbackFromProcess') is True,
            'RUNTIME_READBACK_NOT_FROM_ACTUAL_TEST_PROCESSES')
    pids=set()
    for service in ('hall','gateway'):
        phase=snapshot.get(service,{})
        pid=phase.get('pid')
        require(type(pid) is int and pid>1 and pid not in pids and checked_hash(phase.get('artifactSha256'))
                and phase.get('trust') == 'SIGNED_CANONICAL' and phase.get('manifestSha256') == manifest_sha
                and by_game(phase.get('roomBindings')) == targets, 'HALL_GATEWAY_ACTIVE_BINDING_MISMATCH')
        pids.add(pid)


def validate_inventory(old):
    require(old.get('testAccountsOnly') is True and old.get('mutationFenceHeld') is True
            and old.get('runtimeDatabase') == 'DISPOSABLE_LOCAL', 'ISOLATED_LAUNCH_FENCE_NOT_HELD')
    n=old.get('inFlightPlayingOrCreating')
    require(type(n) is int and n>=0, 'ACTIVE_ROOM_INVENTORY_UNKNOWN')
    require(n==0, 'PLAYING_OR_CREATING_ROOMS_PRESENT')
    locks=old.get('oldRoomLockDigests')
    require(isinstance(locks,list) and bool(locks) and len(set(locks))==len(locks)
            and all(checked_hash(x) for x in locks),'OLD_ROOM_LOCK_SAMPLES_MISSING')


def verify_canary(result, old, targets, manifest_sha):
    require(result.get('isolated') is True and result.get('testAccountsOnly') is True
            and result.get('testLedgerOnly') is True and result.get('manifestSha256') == manifest_sha,
            'NEW_ROOM_CANARY_NOT_BOUND_TO_ISSUANCE')
    samples = result.get('rooms')
    require(isinstance(samples,list) and len(samples)==3*len(targets),'NEW_ROOM_CANARY_COVERAGE_INCOMPLETE')
    seen, instances, observations = set(), set(), []
    for sample in samples:
        n=sample.get('deckSuitCount')
        hall=binding(sample.get('hallLockedBinding',{})); gateway=binding(sample.get('gatewayLockedBinding',{}))
        key=hall['gameId'],n
        instance=sample.get('newRoomInstanceDigest')
        require(type(n) is int and n in (1,2,3) and key not in seen and checked_hash(instance)
                and instance not in instances and sample.get('createdByHall') is True
                and sample.get('attachedByGatewayWss') is True and sample.get('nativePhaseObserved') is True,
                'NEW_ROOM_CANARY_NOT_REAL_OR_DUPLICATE')
        require(hall==gateway==targets.get(key[0]),'NEW_ROOM_RULE_LOCK_MISMATCH')
        suits = [sample.get(k) for k in ('requestedDeckSuitCount','submittedDeckSuitCount','lockedDeckSuitCount')]
        require(all(type(value) is int and value==n for value in suits), 'NEW_ROOM_DECK_SUIT_ROUNDTRIP_MISMATCH')
        # One/two/three refer to deck suits (花色数), not the seating count.
        before=sample.get('normalizedRuleId'); phase=sample.get('nativeAfterOpeningActions')
        require((before==51001001 and phase=='PLAYING' and sample.get('dingqueObserved') is False)
                if n<3 else (before==51001003 and phase=='DINGQUE' and sample.get('dingqueObserved') is True),
                'NEW_ROOM_DINGQUE_PROBE_FAILED')
        seen.add(key); instances.add(instance)
        observations.append({'gameId':key[0], 'requestedDeckSuitCount':suits[0], 'submittedDeckSuitCount':suits[1],
                             'lockedDeckSuitCount':suits[2], 'firstAuthoritativePhase':phase, 'normalizedRuleId':before})
    require(result.get('oldRoomReconnected') is True
            and result.get('oldRoomLockDigests') == old['oldRoomLockDigests']
            and result.get('mutationFenceStillHeld') is True, 'OLD_ROOM_LOCK_CHANGED_OR_NOT_RECHECKED')
    return observations


def allowance(approval, root, run_id, preflight):
    runner=pinned(root,approval.get('releaseProbe'), 'APPROVED_ISOLATED_RELEASE_PROBE_NOT_INSTALLED')
    require(os.access(runner,os.X_OK), 'APPROVED_ISOLATED_RELEASE_PROBE_NOT_EXECUTABLE')
    def probe(phase, bindings=None, manifest_sha=None):
        args = {'phase':phase,'runId':run_id,'scope':SCOPE,'xml':str(root/'config/xml'),
                'inputDigests':preflight['inputDigests'],'bindings':bindings,'manifestSha256':manifest_sha}
        result=invoke([str(runner)],phase.upper(), json.dumps(args,separators=(',',':')).encode())
        require(result.get('runId') == run_id and result.get('scope') == SCOPE
                and result.get('phase') == phase, 'UNBOUND_RUNTIME_PROBE')
        return result
    return probe


def unsigned_source_review(path, preflight):
    value=parse(read(path,'UNSIGNED_SCOPED_REQUEST_MISSING',protected=True))
    require(value.get('kind')=='AOO_SHARED_5100_ISSUER_REQUEST_V1'
            and value.get('purpose')=='LOCAL_SHARED_MAHJONG_5100_NEW_ROOMS_ONLY'
            and value.get('activationAllowed') is False and value.get('consumable') is False
            and value.get('status')=='UNSIGNED_PREPARATION', 'UNSIGNED_REQUEST_IS_NOT_ISSUER_AUTHORITY')
    digests=value.get('ruleSourceDigests',{})
    require(all(digests.get(name,{}).get('new')==digest for name,digest in preflight['inputDigests'].items()),
            'UNSIGNED_REQUEST_DOES_NOT_BIND_5100')
    targets={row['gameId'] for row in preflight['consumers']}
    hashes={row['identity']['gameId']:row['newSourceHash'] for row in value.get('runtimeSourceDigests',[])}
    require(set(value.get('scope',{}).get('effectiveConsumerIds',[]))==targets==hashes.keys()
            and all(checked_hash(hash_value) for hash_value in hashes.values()),
            'UNSIGNED_REQUEST_CONSUMER_SCOPE_MISMATCH')
    return {'kind':'UNSIGNED_REVIEW_ONLY','sha256':sha(read(path,protected=True)),
            'consumerSourceHashes':hashes}


def run(server, xml_root, receipt, unsigned_request=None):
    preflight=source(xml_root)
    receipt['inputs']=preflight['inputDigests']
    receipt['consumers']=preflight['consumers']
    if unsigned_request is not None:
        receipt['phase']='UNSIGNED_SOURCE_REVIEW'
        receipt['unsignedReview']=unsigned_source_review(unsigned_request,preflight)
    receipt['phase']='ADMISSION'
    approval,root=installed(server)
    with receipt_lock(root,'.room-5100-issuance.lock'):
        require(approval.get('expectedInputDigests')==preflight['inputDigests'] and
                source(root/'config/xml')==preflight,'APPROVAL_DIGEST_DOES_NOT_BIND_5100')
        probe=allowance(approval,root,receipt['runId'],preflight)
        receipt['phase']='COMPILER_READBACK'
        compiled=validate_compiled(preflight,probe('compile'))
        receipt['normalizedSourceHashes']=compiled
        receipt['phase']='ROOM_FENCE'
        old=probe('inventory')
        validate_inventory(old)
        receipt['phase']='CURRENT32_SOURCE_ISSUANCE'
        issued=issuer(server,root,approval,receipt['runId'])
        targets, manifest_sha=verify_projection(issued,preflight,compiled,old)
        receipt['verifiedSourceIssuanceSha256']=manifest_sha
        receipt['phase']='ACTUAL_HALL_GATEWAY_READBACK'
        active = probe('readback',list(targets.values()),manifest_sha)
        verify_active(active,targets,manifest_sha)
        receipt['observedIsolatedServices'] = {
            name: {'artifactSha256': active[name]['artifactSha256'], 'loadedManifestSha256': active[name]['manifestSha256'],
                   'bindings': list(targets.values())} for name in ('hall','gateway')
        }
        receipt['phase']='ACTUAL_NEW_ROOM_AND_OLD_LOCK_CANARY'
        receipt['newRoomProbes'] = verify_canary(probe('canary',list(targets.values()),manifest_sha),old,targets,manifest_sha)
        require(source(xml_root)==preflight and source(root/'config/xml')==preflight,
                'SHARED_XML_CHANGED_DURING_REVIEW')
        receipt['phase']='VERIFIED'
        receipt['status']='ISOLATED_GATE_PASSED_NOT_PUBLISHED'
        receipt['sameVersionIsolatedConsumers']=True
        receipt['testedDeckSuitCounts']=[1,2,3]
        receipt['retainedOldRoomLocks']=True


@contextmanager
def receipt_lock(directory,name='.gate.lock'):
    with os.fdopen(os.open(directory/name,os.O_RDWR|os.O_CREAT|getattr(os,'O_NOFOLLOW',0),0o600),'w') as lock:
        try:
            fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError:
            raise Refused('PUBLICATION_GATE_ALREADY_RUNNING') from None
        yield


def emit(directory, receipt):
    # Atomic and durable; an unsuccessful retry never inherits another run's receipt.
    with tempfile.NamedTemporaryFile(dir=directory,mode='wb',prefix='.receipt-',delete=False) as f:
        name=f.name
        raw=(json.dumps(receipt,sort_keys=True,ensure_ascii=False,separators=(',',':'))+'\n').encode()
        f.write(raw); f.flush(); os.fsync(f.fileno())
    dest=directory/(receipt['runId']+'.json')
    try:
        os.replace(name,dest)
        fd=os.open(directory,os.O_RDONLY)
        try: os.fsync(fd)
        finally: os.close(fd)
    finally:
        Path(name).unlink(missing_ok=True)
    sys.stdout.buffer.write(raw)


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--receipt-dir',type=Path,required=True,help='existing private /tmp/aoo-room-5100-… directory')
    p.add_argument('--xml',type=Path,help='optional isolated XML clone, never overrides approved digest')
    p.add_argument('--unsigned-request',type=Path,help='optional previously prepared scope review in the private receipt directory')
    args=p.parse_args()
    server=Path(__file__).resolve().parents[3]
    directory=args.receipt_dir.resolve(strict=True)
    st=directory.stat()
    require(directory.resolve()==directory and directory.parent==Path('/tmp').resolve()
            and directory.name.startswith('aoo-room-5100-') and directory.is_dir()
            and st.st_uid==os.getuid() and not st.st_mode&0o077,'RECEIPT_DIRECTORY_NOT_PRIVATE_TEMP')
    xml_root=args.xml.resolve(strict=True) if args.xml else server/'config/xml'
    if args.xml:
        require(xml_root.resolve()==xml_root and xml_root.is_relative_to(directory),
                'CUSTOM_XML_REQUIRES_ISOLATED_DIRECTORY')
    unsigned=args.unsigned_request.resolve(strict=True) if args.unsigned_request else None
    if unsigned:
        require(unsigned.parent==directory and unsigned.name.endswith('.json'),
                'UNSIGNED_REQUEST_REQUIRES_ISOLATED_DIRECTORY')
    receipt={'kind':SCHEMA,'scope':SCOPE,'runId':secrets.token_hex(16),'active':False,
             'published':False,'phase':'SOURCE_PREFLIGHT','status':'BLOCKED'}
    try:
        with receipt_lock(directory):
            run(server,xml_root,receipt,unsigned)
    except Refused as error:
        receipt['reason']=str(error)
    except (KeyError,TypeError,AttributeError,ValueError,OSError):
        receipt['reason']='REQUIRED_GATE_EVIDENCE_MALFORMED_OR_UNAVAILABLE'
    emit(directory,receipt)
    return 0 if receipt['status']=='ISOLATED_GATE_PASSED_NOT_PUBLISHED' else 2


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (Refused,OSError):
        print('Cannot create a safe 5100 gate receipt',file=sys.stderr)
        sys.exit(2)
