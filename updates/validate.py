#!/usr/bin/env python3
"""Strict schema checks for local and CI release preparation, no pip packages."""
import argparse
import datetime as dt
import json
from pathlib import Path
import re

MAX_I = 2**63 - 1
ID = r'[a-z0-9][a-z0-9._-]{0,79}'
DIGEST = r'[0-9a-f]{64}'
CHANNELS = {'stable':'STABLE', 'beta':'BETA', 'nightly':'NIGHTLY', 'emergency':'EMERGENCY'}

def obj(value, keys):
    if type(value) is not dict or set(value) != set(keys.split()):
        raise ValueError('unexpected or missing properties')
    return value

def integer(value, lo, hi=MAX_I):
    if type(value) is not int or not lo <= value <= hi:
        raise ValueError(f'expected an integer in {lo}..{hi}')
    return value

def string(value, limit, pattern=None, no_control=False):
    if type(value) is not str or not value.strip() or len(value.encode('utf-16-le')) // 2 > limit or '\x00' in value:
        raise ValueError('invalid string')
    if (pattern and not re.fullmatch(pattern, value)) or (no_control and re.search(r'[\x00-\x1f\x7f-\x9f]',value)):
        raise ValueError('invalid string format')
    return value

def string_list(value, limit=128):
    if type(value) is not list or len(value)>32:
        raise ValueError('invalid list')
    for item in value:
        string(item,limit,no_control=True)

def id_list(value):
    if type(value) is not list or len(value)>32:
        raise ValueError('invalid ID list')
    for item in value:
        string(item,80,ID)
    if len(set(value)) != len(value):
        raise ValueError('duplicate update ID')
    return value

def flag(value):
    if type(value) is not bool:
        raise ValueError('invalid boolean')

def unique(pairs):
    values = {}
    for k,v in pairs:
        if k in values:
            raise ValueError('duplicate field')
        values[k]=v
    return values

def timestamp(value):
    return dt.datetime.fromisoformat(string(value,40,r'\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,6})?Z').replace('Z','+00:00'))

def validate(raw, channel=None, now=None, publish=False, trust_build=None):
    if type(raw) is not bytes or not 1 <= len(raw) <= 16384:
        raise ValueError('manifest limit')
    value = json.loads(raw.decode('utf-8'),object_pairs_hook=unique)
    f = obj(value,'schema id sequence channel published expires changes fixes compatibility requiresReconnect settings apk targetBuild generation revision supersedes')
    integer(f['schema'],2,2)
    uid = string(f['id'],80,ID)
    integer(f['generation'],1); integer(f['revision'],1)
    supersedes = id_list(f['supersedes'])
    if uid in supersedes:
        raise ValueError('update cannot supersede its own ID')
    b = obj(f['targetBuild'],'buildId gitSha apkSha256 certificateSha256 adbEngine hotfixEngine configSchema databaseSchema migration defaultsSha256 applicationId')
    string(b['buildId'],96,r'[a-z0-9][a-z0-9._-]{0,95}')
    if not int(string(b['gitSha'],40,r'[0-9a-f]{40}'),16):
        raise ValueError('target Git SHA cannot be zero')
    for digest in ('apkSha256','certificateSha256','defaultsSha256'):
        string(b[digest],64,DIGEST)
    string(b['adbEngine'],80,ID)
    string(b['applicationId'],128,r'[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+')
    for field in ('hotfixEngine','configSchema','migration'):
        integer(b[field],1,1000)
    integer(b['databaseSchema'],0,1000)
    integer(f['sequence'],1)
    if f['channel'] not in CHANNELS.values() or (channel and f['channel'] != CHANNELS[channel]):
        raise ValueError('channel mismatch')
    published, expires = timestamp(f['published']), timestamp(f['expires'])
    if not published < expires < published + dt.timedelta(days=366):
        raise ValueError('invalid validity duration')
    now = now or dt.datetime.now(dt.timezone.utc)
    if publish:
        if expires <= now or published > now + dt.timedelta(minutes=5):
            raise ValueError('cannot publish expired or future manifest')
        if trust_build is None or b != trust_build:
            raise ValueError('publishing requires exact trusted build metadata from the release APK')
    string(f['changes'],3500)
    if not id_list(f['fixes']):
        raise ValueError('at least one fix ID is required')
    c = obj(f['compatibility'],'minAppCode maxAppCode minApi maxApi manufacturers models oneUi')
    integer(c['maxAppCode'],integer(c['minAppCode'],1))
    integer(c['maxApi'],integer(c['minApi'],30,1000),1000)
    string_list(c['manufacturers']); string_list(c['models'])
    if c['oneUi'] is not None:
        raise ValueError('One UI version is not publicly verifiable in app')
    flag(f['requiresReconnect'])
    if f['settings'] is not None:
        s = obj(f['settings'],'connectTimeoutSeconds discoveryMillis preferIpv6 logLines')
        integer(s['connectTimeoutSeconds'],4,30); integer(s['discoveryMillis'],2000,20000)
        flag(s['preferIpv6']); integer(s['logLines'],100,500)
    if f['apk'] is not None:
        a = obj(f['apk'],'tag asset versionCode versionName bytes sha256 certificateSha256')
        for label,limit,pattern in [
            ('tag',80,r'v[0-9][0-9A-Za-z._-]{0,78}'),
            ('asset',100,r'Relay-ADB(?:-[0-9A-Za-z._-]+)?\.apk')
        ]:
            if '..' in string(a[label],limit,pattern): raise ValueError('invalid release name')
        integer(a['versionCode'],1); string(a['versionName'],64); integer(a['bytes'],1,157286400)
        string(a['sha256'],64,DIGEST); string(a['certificateSha256'],64,DIGEST)
        if a['versionCode'] <= c['maxAppCode'] or a['certificateSha256'] != b['certificateSha256']:
            raise ValueError('APK must advance version and keep the verified signer')
    if f['settings'] is None and f['apk'] is None:
        raise ValueError('empty update')
    return f

if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('input',type=Path)
    parser.add_argument('--channel',choices=CHANNELS)
    parser.add_argument('--publish',action='store_true')
    parser.add_argument('--print-sequence',action='store_true')
    parser.add_argument('--expected-build',type=Path,help='JSON object from CI-verified exact installed release APK')
    parser.add_argument('--print-revision',action='store_true')
    args=parser.parse_args()
    expected = json.loads(args.expected_build.read_text(), object_pairs_hook=unique) if args.expected_build else None
    validated=validate(args.input.read_bytes(),args.channel,publish=args.publish,trust_build=expected)
    if args.print_sequence:
        print(validated['sequence'])
    elif args.print_revision:
        print(validated['generation'], validated['revision'])
    else:
        print(f"Validated update {validated['id']} sequence {validated['sequence']}.")
