"""Python 3.11+ package check. Use a trusted platform ZIP and its .sha256 sidecar."""
import hashlib
import io
import json
import locale
import os
from pathlib import Path
import re
import secrets
import struct
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import build_opener, ProxyHandler, Request
import zipfile



# Logs carry Chinese text; never crash on a console or pipe whose encoding lacks it (English Windows).
sys.stdout.reconfigure(errors='backslashreplace')

def folder_prefix(name, fallback):
    """java.exe cannot start from a path the Windows ANSI code page cannot represent (Chinese on English
    Windows); keep the Chinese name where it works and fall back to ASCII elsewhere."""
    if os.name == 'nt':
        try:
            name.encode(locale.getencoding())
        except UnicodeEncodeError:
            return fallback
    return name

def synthetic_ct(syntax='1.2.840.10008.1.2.1', frame=None, bits=12):
    """Small explicit VR little-endian Part 10 test object, no patient data."""
    def tag(group, key, vr, value):
        if isinstance(value, int):
            value = struct.pack('<H', value)
        if isinstance(value, str):
            value = value.encode('ascii')
        if len(value) % 2:
            value += b'\0' if vr == 'UI' else b' '
        head = struct.pack('<HH2s', group, key, vr.encode())
        size = struct.pack('<HI', 0, len(value)) if vr in ('OW', 'OB') else struct.pack('<H', len(value))
        return head + size + value

    pixels = tag(32736, 16, 'OW', struct.pack('<64H', *range(64)))
    if frame is not None:
        frame += bytes(len(frame) % 2)
        pixels = (struct.pack('<HH2sHI', 32736, 16, b'OB', 0, 0xffffffff)
                  + struct.pack('<HHI', 65534, 57344, 0)
                  + struct.pack('<HHI', 65534, 57344, len(frame)) + frame
                  + struct.pack('<HHI', 65534, 57565, 0))
    sop = '1.2.840.10008.5.1.4.1.1.2'
    uid = '2.25.' + str(secrets.randbits(120))
    meta = (tag(2, 1, 'OB', b'\0\1') + tag(2, 2, 'UI', sop) + tag(2, 3, 'UI', uid)
            + tag(2, 16, 'UI', syntax) + tag(2, 18, 'UI', uid + '.3'))
    return (bytes(128) + b'DICM' + tag(2, 0, 'UL', struct.pack('<I', len(meta))) + meta
            + tag(8, 22, 'UI', sop) + tag(8, 24, 'UI', uid) + tag(8, 96, 'CS', 'CT')
            + tag(16, 16, 'PN', 'TEST^ONLY') + tag(16, 32, 'LO', 'QA001')
            + tag(32, 13, 'UI', uid + '.1') + tag(32, 14, 'UI', uid + '.2')
            + tag(40, 2, 'US', 1) + tag(40, 4, 'CS', 'MONOCHROME2')
            + tag(40, 16, 'US', 8) + tag(40, 17, 'US', 8)
            + b''.join(tag(40, 256 + i, 'US', n) for i, n in enumerate((16, bits, bits - 1, 0)))
            + pixels), uid


# Lossless JPEG 2000 codestream of the same 8x8 ramp (16 bits, values 0..63); only OpenCV decodes it.
J2K_RAMP = bytes.fromhex(
    'ff4fff5100290000000000080000000800000000000000000000000800000008000000000000000000010f0101ff52000c0000000100030404'
    '0001ff5c000d4080888890888890888890ff640025000143726561746564206279204f70656e4a5045472076657273696f6e20322e352e34'
    'ff90000a00000000003c0001ff93cffc300c0a0cbfc0007c20c003ea020003043fc0003a1c001f38300cff7f0b3d87c000114000f9018022'
    '17037fe7ffd9')


def exercise(url, token, command, home):
    opener = build_opener(ProxyHandler({}))
    headers = {'X-Dcmknife-Request': '1'}

    def api(route, body=None, expected=None):
        raw = isinstance(body, bytes)
        data = body if body is None or raw else json.dumps(body).encode()
        request = Request(url + '/api/' + route, data, headers)
        request.add_header('Content-Type', 'application/octet-stream' if raw else 'application/json')
        try:
            response = opener.open(request, timeout=20)
        except HTTPError as error:
            if error.code == expected:
                error.close()
                return
            raise RuntimeError((route, error.code, error.read()[:500])) from error
        with response:
            assert expected is None, (route, response.status, expected)
            return json.load(response) if response.headers.get_content_type() == 'application/json' else response.read()

    with opener.open(url, timeout=10) as page:
        assets = re.findall(r'(?:src|href)="(/assets/[^"]+)"', page.read().decode())
    assert any(a.endswith('.css') for a in assets)
    code = b''.join(opener.open(url + a, timeout=10).read() for a in assets if a.endswith('.js'))
    for route in ('nodes', 'files', 'send', 'batch', 'scp', 'diagnosis'):
        assert ('#/' + route).encode() in code, route
    assert api('session')['remote']
    api('nodes', expected=401)
    headers['Authorization'] = 'Bearer ' + api('session/login', {'token': token})['session']
    root = Path(api('files/roots')[0]['path'])
    api('files?' + urlencode({'path': root.parent}), expected=403)
    data, uid = synthetic_ct()
    source = api('files/upload?' + urlencode({'dir': root, 'name': 'ct.dcm'}), data)['path']

    def inspect(path):
        return json.dumps(api('files/inspect?' + urlencode({'path': path}))['dataset'])

    assert uid in inspect(source)
    assert api('files/thumbnail?' + urlencode({'path': source})).startswith(b'\x89PNG')
    thumbs = []
    for name, syntax, frame in (('native.dcm', '1.2.840.10008.1.2.1', None),
                                ('j2k.dcm', '1.2.840.10008.1.2.4.90', J2K_RAMP)):
        path = api('files/upload?' + urlencode({'dir': root, 'name': name}),
                   synthetic_ct(syntax, frame, bits=16)[0])['path']
        thumbs.append(api('files/thumbnail?' + urlencode({'path': path})))
    assert thumbs[0].startswith(b'\x89PNG') and thumbs[1] == thumbs[0], 'JPEG 2000 thumbnail differs'

    def task(kind, **options):
        job = api('tasks/' + kind, options)
        deadline = time.monotonic() + 30
        while job['state'] == 'RUNNING' and time.monotonic() < deadline:
            time.sleep(.1)
            job = api('tasks/' + job['id'])
        assert job['state'] == 'SUCCEEDED', job
        return job['result']

    task('edit', inputs=[source], sets={'(0010,0020):LO': 'QA002'}, outputDir=str(root / 'out'))
    edited = str(root / 'out' / 'ct.dcm')
    assert 'QA002' in inspect(edited) and 'QA001' in inspect(source)
    task('anon', inputs=[source], outputDir=str(root / 'anon'))
    anon = next(p for p in (root / 'anon').rglob('*') if p.is_file())
    assert 'ANON' in inspect(str(anon)) and 'TEST^ONLY' not in inspect(str(anon))
    receiver = api('scp/store/start', {'aet': 'RECV', 'port': 0, 'path': str(root / 'recv')})
    api('nodes', {'name': 'qa', 'host': '127.0.0.1', 'port': receiver['summary']['port'],
                  'aet': 'RECV', 'production': False})
    assert api('nodes/echo', {'name': 'qa'})['status']['hex'] == '0x0000'
    assert task('store', inputs=[edited], node='qa')['succeeded'] == 1
    assert api('scp/store/stop', {})['summary']['filesStored'] == 1
    received = next(p for p in (root / 'recv').rglob('*') if p.is_file())
    saved = inspect(str(received))
    assert uid in saved and 'QA002' in saved
    assert api('files/download', {'paths': [source]}) == data
    with zipfile.ZipFile(io.BytesIO(api('files/download', {'paths': [source, edited]}))) as z:
        assert [z.read(n) for n in z.namelist()] == [data, Path(edited).read_bytes()]
    file = str(root / 'list.json')
    doc = api('scp/mwl/worklist/open', {'path': file})
    for patient in ('QA001', 'QA002'):
        doc['entries'] = [{'patientId': patient, 'modality': 'CT'}]
        doc = api('scp/mwl/worklist/save', {'path': file, 'document': doc})
        if patient == 'QA001':
            port = api('scp/mwl/start', {'aet': 'RIS', 'port': 0, 'path': file})['summary']['port']
        result = subprocess.check_output(command + ['find', f'RIS@127.0.0.1:{port}', '--level', 'MWL',
                                         '-k', 'PatientID=', '--format', 'json', '--home', str(home)], timeout=20)
        assert patient in json.dumps(json.loads(result)['result'])
    api('scp/mwl/stop', {})
    for direction in ('INBOUND', 'OUTBOUND'):
        history = api('diagnosis?direction=' + direction + '&outcome=ESTABLISHED')
        assert history['total'] >= 4, history
        assert api('diagnosis/detail?key=' + history['items'][0]['key'])['presentationContexts']
    api('session/logout', {})
    api('files/roots', expected=401)
    print('PASS assets, login, scope, upload, thumbnail, J2K thumbnail, edit, anon, Echo, Store, ZIP, MWL reload, reports, logout')


def run(archive):
    with archive.open('rb') as stream:
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    assert digest == archive.with_suffix('.zip.sha256').read_text().split()[0]
    parent = archive.parent if os.name == 'nt' else None
    with tempfile.TemporaryDirectory(prefix=folder_prefix('影像 验收 ', 'ui smoke '), dir=parent) as tmp:
        with zipfile.ZipFile(archive) as bundle:
            assert bundle.testzip() is None
            bundle.extractall(tmp)
            if os.name != 'nt':
                for entry in bundle.infolist():
                    if not entry.is_dir():
                        (Path(tmp) / entry.filename).chmod((entry.external_attr >> 16) & 0o777)
        app = Path(tmp) / archive.stem
        command = ([str(app / 'runtime/bin/java.exe'), '-Dorg.sqlite.lib.path=' + str(app / 'lib/native'),
                    '-Djava.library.path=' + str(app / 'lib/native'), '-cp', str(app / 'lib/*'), 'io.dcmknife.cli.Main']
                   if os.name == 'nt' else [str(app / 'dcmknife')])
        command_home = ['--home', str(app)]
        version = subprocess.check_output(command + ['version', '--format', 'json'] + command_home, timeout=20)
        assert json.loads(version)['ok']
        print(archive.name, digest, 'CRC and version OK', flush=True)
        token = secrets.token_hex(32)
        process = subprocess.Popen(command + ['ui', '--listen', '0.0.0.0', '--token', token, '--root', str(Path(tmp) / 'share'),
                                   '--no-open', '--format', 'json'] + command_home, stdout=subprocess.PIPE)
        try:
            startup = json.loads(process.stdout.readline())
            assert startup['ok'], startup.get('error')
            url = startup['result']['url']
            exercise(url, token, command, app)
        finally:
            process.terminate()
            process.wait(timeout=15)


if __name__ == '__main__':
    if not __debug__:
        raise SystemExit('Run without -O so acceptance assertions are enabled')
    run(Path(sys.argv[1]).resolve())
