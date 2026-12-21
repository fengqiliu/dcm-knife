"""Run a trusted phase 3 ZIP in isolation. Requires Python 3.11+ and its SHA-256 sidecar."""
import argparse
import base64
import runpy
from urllib.parse import urlencode
from urllib.request import build_opener, ProxyHandler
from urllib.error import HTTPError
import hashlib
import json
import locale
import os
from pathlib import Path
import queue
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zipfile
from contextlib import contextmanager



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

def check(ok, message):
    if not ok:
        raise RuntimeError(message)


def log(**data):
    print(json.dumps(data, ensure_ascii=False), flush=True)


class Package:
    def __init__(self, archive, root):
        with archive.open('rb') as raw:
            sha = hashlib.file_digest(raw, 'sha256').hexdigest()
        check(sha == archive.with_suffix('.zip.sha256').read_text().split()[0], 'SHA-256 mismatch')
        with zipfile.ZipFile(archive) as bundle:
            check(bundle.testzip() is None, 'ZIP CRC failure')
            bundle.extractall(root)
            if os.name != 'nt':
                for entry in bundle.infolist():
                    if not entry.is_dir():
                        (root / entry.filename).chmod((entry.external_attr >> 16) & 0o777)
        self.app = root / archive.stem
        self.home = root / 'qa'
        self.home.mkdir()
        self.files = root / 'images'
        self.files.mkdir()
        native = self.app / 'lib/native'
        check((native / {'win32': 'sqlitejdbc.dll', 'darwin': 'libsqlitejdbc.dylib'}.get(sys.platform, 'libsqlitejdbc.so')).is_file(),
              'missing SQLite native library')
        self.cmd = ([str(self.app / 'runtime/bin/java.exe'), '-Xmx256m', '-Dorg.sqlite.lib.path=' + str(native),
                     '-Djava.library.path=' + str(native), '-cp', str(self.app / 'lib/*'), 'io.dcmknife.cli.Main'] if os.name == 'nt'
                    else [str(self.app / 'dcmknife')])
        self.env = dict(os.environ, JAVA_TOOL_OPTIONS='-Xmx256m')
        log(archive=archive.name, sha256=sha, version=self.run('version')['result'])

    def run(self, *args, timeout=90):
        proc = subprocess.run(self.cmd + list(map(str, args)) + ['--home', str(self.home), '--format', 'json'],
                              capture_output=True, timeout=timeout, env=self.env)
        check(proc.returncode == 0, (args, proc.returncode, proc.stdout[-1000:], proc.stderr[-1000:]))
        result = json.loads(proc.stdout)
        check(result['ok'] and not any(w['code'] == 'HOME_FALLBACK' for w in result['warnings']), result)
        return result

    def index(self, stage, indexed, unchanged, removed=0):
        result = self.run('scp', 'qr', '--reindex-only', '--dir', self.files, timeout=2100)['result']
        log(stage=stage, **result)
        check(result['done'] and not result['failed'] and result['indexed'] == indexed
              and result['unchanged'] == unchanged and result['removed'] == removed, result)
        return result['elapsedMs']

    @contextmanager
    def serve(self, kind, aet, folder, associations):
        command = self.cmd + ['scp', kind, '--port', '0', '--bind', '127.0.0.1', '--aet', aet,
                              '--dir', str(folder), '--max-associations', str(associations),
                              '--duration', '180', '--home', str(self.home), '--format', 'jsonl']
        with tempfile.TemporaryFile() as err:
            proc = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=err, env=self.env)
            ready = queue.Queue()
            last = []

            def read():
                try:
                    for line in proc.stdout:
                        event = json.loads(line)
                        if event['event'] == 'scp_started':
                            ready.put(event['port'])
                        if event['event'] == 'result':
                            last.append(event)
                finally:
                    ready.put(None)

            thread = threading.Thread(target=read, daemon=True)
            thread.start()
            try:
                port = ready.get(timeout=300)
                if port is None:
                    err.seek(0)
                    raise RuntimeError((kind, last, err.read()[-1000:]))
                yield f'{aet}@127.0.0.1:{port}'
                rc = proc.wait(timeout=30)
                thread.join(5)
                check(rc == 0 and last and last[0]['ok'], (kind, rc, last))
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait(timeout=10)
                thread.join(5)
                proc.stdout.close()


def exercise(pkg, scale):
    studies, per_series = (1000, 50) if scale else (2, 3)
    count = studies * 2 * per_series
    start = time.monotonic()
    generated = pkg.run('gen', '--template', 'builtin:CT', '--studies', studies, '--series', 2,
                        '--instances', per_series, '-o', pkg.files, timeout=3600)['result']
    check(generated['succeeded'] == count and not generated['failed'], generated)
    files = list(pkg.files.glob('*.dcm'))
    check(len(files) == count, 'unexpected DICOM file count')
    log(stage='gen', elapsedSeconds=round(time.monotonic() - start, 3),
        bytes=sum(f.stat().st_size for f in files), **generated)
    first = pkg.index('initial', count, 0)
    second = pkg.index('unchanged', 0, count)
    log(databaseBytes=(pkg.home / 'data/index.db').stat().st_size)
    # Only change synthetic files inside this run's temporary directory.
    changed = files[0]
    stat = changed.stat()
    os.utime(changed, ns=(stat.st_atime_ns, stat.st_mtime_ns + 5_000_000_000))
    missing = files[1].rename(pkg.home / files[1].name)
    pkg.index('updated-and-removed', 1, count - 2, 1)
    missing.rename(files[1])
    pkg.index('restored', 1, count - 1)
    received = pkg.home / 'dest'
    received.mkdir()
    with pkg.serve('store', 'DEST', received, 1) as dest:
        pkg.run('node', 'add', 'dest', dest)
        with pkg.serve('qr', 'TESTQR', pkg.files, 6) as peer:
            def find(level, *keys):
                params = [arg for key in keys for arg in ('-k', key)]
                res = pkg.run('find', peer, '--level', level, '--max-results', max(studies, per_series) + 1, *params)
                check(not res['result']['truncated'], 'unexpected truncation')
                return res['result']['matches'], res['diagnosis']['timings']['totalMs']

            patients, _ = find('PATIENT', 'PatientID=TEST1')
            check(len(patients) == 1, 'patient match')
            all_studies, elapsed = find('STUDY', 'PatientID=TEST*')
            check(len(all_studies) == studies, 'study count')
            log(stage='study-find', matches=len(all_studies), associationMs=elapsed)
            study = next(row for row in all_studies if row['PatientID'] == 'TEST1')
            study_key = 'StudyInstanceUID=' + study['StudyInstanceUID']
            series, _ = find('SERIES', study_key)
            check(len(series) == 2, 'series count')
            series_key = 'SeriesInstanceUID=' + series[0]['SeriesInstanceUID']
            images, _ = find('IMAGE', study_key, series_key)
            check(len(images) == per_series, 'instance count')
            uid = images[0]['SOPInstanceUID']
            check((pkg.files / (uid + '.dcm')).exists(), 'query returned unknown instance')
            keys = ['--level', 'IMAGE', '-k', study_key, '-k', series_key, '-k', 'SOPInstanceUID=' + uid]
            for operation, options, directory in [('move', ['--dest', 'DEST'], received),
                                                   ('get', ['-o', pkg.home / 'get'], pkg.home / 'get')]:
                res = pkg.run(operation, peer, *keys, *options)['result']
                check(res['completed'] == 1 and res['failed'] == 0, res)
                paths = list(directory.rglob('*.dcm'))
                check(len(paths) == 1 and paths[0].stem == uid, (operation, paths))
                ds = pkg.run('dump', paths[0])['result']
                identifiers = {tag.get('keyword'): tag.get('values') for tag in ds['dataset']}
                check(identifiers.get('SOPInstanceUID') == [uid], operation + ' returned different UID')
                log(stage=operation, completed=res['completed'], uid=uid)
    mcp(pkg, files[0])
    hl7(pkg)
    if scale:
        check(first < 1800000 and second * 5 < first and elapsed < 2000, 'scale targets not met')
    if os.name == 'posix':
        import resource
        log(maxChildRssKiB=resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss)
    log(status='PASS', count=count)


def hl7(pkg):
    """One GB18030 order declared as UTF-8: diagnosed by dump, sent unchanged, saved byte for byte and accepted."""
    order = ('MSH|^~\\&|HIS|H1|RIS|R1|20260101120000||ORM^O01|SMOKE1|P|2.4||||||UNICODE UTF-8\r'
             'PID|1||SMOKE||测试患者||19800101|M\rORC|NW|O1\rOBR|1|O1||CT001^CHEST CT\r').encode('gb18030')
    source = pkg.home / 'order.hl7'
    source.write_bytes(order)
    message = pkg.run('hl7', 'dump', source)['result']['files'][0]['messages'][0]
    check(message['charset']['verdict'] == 'MISMATCH_SUSPECTED' and message['charset']['suggested'] == 'GB18030',
          message['charset'])
    fields = {f['hl7Path']: f['value'] for s in message['segments'] for f in s['fields']}
    check(fields.get('PID-5') == '测试患者', 'HL7 patient name was not decoded')
    received = pkg.home / 'hl7-received'
    with pkg.serve('hl7', 'SMOKE', received, 1) as peer:
        sent = pkg.run('hl7', 'send', peer.split('@')[1], source)['result']
        check(sent['accepted'] == 1 and sent['items'][0]['ack']['code'] == 'AA', sent)
    saved = list(received.glob('*.hl7'))
    check(len(saved) == 1 and saved[0].read_bytes() == order, ('HL7 message was changed', saved))
    log(stage='hl7', accepted=sent['accepted'], file=saved[0].name)


def mcp(pkg, sample):
    """dcmknife mcp over stdio: initialize, tools/list, version, a masked dump, and exit on stdin EOF."""
    proc = subprocess.Popen(pkg.cmd + ['mcp', '--root', str(pkg.files), '--home', str(pkg.home)],
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env=pkg.env)
    lines = []
    try:
        def request(id_, method, params):
            message = {'jsonrpc': '2.0', 'id': id_, 'method': method, 'params': params}
            proc.stdin.write((json.dumps(message, ensure_ascii=False) + '\n').encode('utf-8'))
            proc.stdin.flush()
            while True:
                line = proc.stdout.readline()
                check(line, ('mcp closed stdout', method))
                lines.append(line)
                reply = json.loads(line)
                if reply.get('id') == id_ and 'method' not in reply:
                    check('error' not in reply, reply)
                    return reply['result']

        init = request(1, 'initialize', {'protocolVersion': '2025-06-18', 'capabilities': {},
                                         'clientInfo': {'name': 'smoke', 'version': '1'}})
        proc.stdin.write(b'{"jsonrpc":"2.0","method":"notifications/initialized"}\n')
        proc.stdin.flush()
        names = {tool['name'] for tool in request(2, 'tools/list', {})['tools']}
        check({'version', 'dump', 'store', 'scp_store_start'} <= names, names)
        version = request(3, 'tools/call', {'name': 'version', 'arguments': {}})
        check(not version['isError'] and version['structuredContent']['ok'], version)
        dump = request(4, 'tools/call', {'name': 'dump', 'arguments': {'paths': [str(sample)]}})
        values = {tag.get('keyword'): tag.get('values') for tag in dump['structuredContent']['result']['dataset']}
        check(values.get('PatientName') == ['***'] and dump.get('_meta', {}).get('dcmknife/masked'), values)
        proc.stdin.close()
        rc = proc.wait(timeout=10)
        lines.extend(proc.stdout.readlines())
        check(rc == 0, ('mcp exit code', rc))
        check(all(json.loads(line)['jsonrpc'] == '2.0' and not line.endswith(b'\r\n') for line in lines), lines)
        log(stage='mcp', protocolVersion=init['protocolVersion'], tools=len(names), status='PASS')
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)
        proc.stdout.close()


# Lossless encodings of the 8x8 ramp 0..63 from phase2-smoke.synthetic_ct.
# DCMTK 3.6.9 dcmcjpeg/dcmcjpls and OpenJPEG 2.5.3 (Pillow I;16, no_jp2=True).
FRAMES = {
    '70': '/9j/4AAQSkZJRgABAQAAAQABAAD/wwALEAAIAAgBAREA/8QAFgABAQEAAAAAAAAAAAAAAAAAAQQQ/9oACAEBAAEAAMqq0KqtCqrQqq0KqtCqrQqq0Kqv///Z',
    '80': '/9j/9wALEAAIAAgBAREA//gADQH//wASAEMBFABA/9oACAEBAAAAAKAMAYAwDAMBgMEIBQAgCAIBAIBQ6AwMDAwMDACMgYGDBgwYAmQYMGDBgwBMgwYMGDDALIYYYYYYBZDDDDDDAP//2Q==',
    '90': '/0//UQApAAAAAAAIAAAACAAAAAAAAAAAAAAACAAAAAgAAAAAAAAAAAABDwEB/1IADAAAAAEAAwQEAAH/XAANQICIiJCIiJCIiJD/ZAAlAAFDcmVhdGVkIGJ5IE9wZW5KUEVHIHZlcnNpb24gMi41LjT/kAAKAAAAAAA8AAH/k8/8MAwKDL/AAHwgwAPqAgADBD/AADocAB84MAz/fws9h8AAEUAA+QGAIhcDf+f/2Q==',
}


JXL_LOSSLESS = '1.2.840.10008.1.2.4.110'


def pixel_file(number, pixels, photometric='MONOCHROME2', allocated=16, stored=12, signed=0, planar=None, frames=1,
               size=16, syntax='1.2.840.10008.1.2.1'):
    """Explicit VR little-endian test object with the given pixel module, no patient data. A list of pixels is written
    as encapsulated fragments, one per frame."""
    def tag(group, key, vr, value):
        if isinstance(value, int):
            value = struct.pack('<H', value)
        if isinstance(value, str):
            value = value.encode('ascii')
        if len(value) % 2:
            value += b'\0' if vr == 'UI' else b' '
        size = struct.pack('<HI', 0, len(value)) if vr in ('OW', 'OB') else struct.pack('<H', len(value))
        return struct.pack('<HH2s', group, key, vr.encode()) + size + value

    if isinstance(pixels, list):
        fragments = [b''] + [f + bytes(len(f) % 2) for f in pixels]
        pixels = (struct.pack('<HH2sHI', 32736, 16, b'OB', 0, 0xffffffff)
                  + b''.join(struct.pack('<HHI', 65534, 57344, len(f)) + f for f in fragments)
                  + struct.pack('<HHI', 65534, 57565, 0))
    else:
        pixels = tag(32736, 16, 'OW' if allocated == 16 else 'OB', pixels)
    sop, uid = '1.2.840.10008.5.1.4.1.1.7', '2.25.%d' % (9000 + number)
    meta = (tag(2, 1, 'OB', b'\0\1') + tag(2, 2, 'UI', sop) + tag(2, 3, 'UI', uid)
            + tag(2, 16, 'UI', syntax) + tag(2, 18, 'UI', '2.25.1'))
    data = (bytes(128) + b'DICM' + tag(2, 0, 'UL', struct.pack('<I', len(meta))) + meta
            + tag(8, 22, 'UI', sop) + tag(8, 24, 'UI', uid) + tag(16, 32, 'LO', 'QA001')
            + tag(40, 2, 'US', 3 if photometric == 'RGB' else 1) + tag(40, 4, 'CS', photometric)
            + (tag(40, 6, 'US', planar) if planar is not None else b'') + tag(40, 8, 'IS', str(frames))
            + tag(40, 16, 'US', size) + tag(40, 17, 'US', size) + tag(40, 256, 'US', allocated)
            + tag(40, 257, 'US', stored) + tag(40, 258, 'US', stored - 1) + tag(40, 259, 'US', signed)
            + pixels)
    return data, uid


def transcode(pkg, command, disabled, preview):
    """Compress to lossless JPEG XL; the command itself decodes every frame and compares it with the source."""
    ramp = range(256)
    rgb = bytes(v * k % 256 for v in ramp for k in (1, 3, 7))
    planes = b''.join(bytes(v * k % 256 for v in ramp) for k in (1, 3, 7))
    cases = {
        'gray12': dict(pixels=struct.pack('<256H', *(v * 16 for v in ramp))),
        'signed16': dict(pixels=struct.pack('<256h', *(v * 200 - 25000 for v in ramp)), stored=16, signed=1),
        'rgb': dict(pixels=rgb, photometric='RGB', allocated=8, stored=8, planar=0),
        'rgb-planar': dict(pixels=planes + bytes(reversed(planes)), photometric='RGB', allocated=8, stored=8,
                           planar=1, frames=2),
        # Old-style overlay in an unused high bit: the codec does not keep it, so nothing may be written.
        'overlay': dict(pixels=struct.pack('<256H', *(v * 16 | (0x8000 if v % 7 == 0 else 0) for v in ramp))),
    }
    # Two frames each: dcm4che cannot recompress a file whose first fragment is larger than all its raw pixels,
    # which only happens with tiny or pure-noise single frames such as these 8x8 ramps.
    for ts, frame in FRAMES.items():
        cases['ts' + ts] = dict(pixels=[base64.b64decode(frame)] * 2, stored=16, frames=2, size=8,
                                syntax='1.2.840.10008.1.2.4.' + ts)
    suffix = '-nolib' if disabled else ''
    source, target = pkg.home / ('jxl-in' + suffix), pkg.home / ('jxl-out' + suffix)
    source.mkdir()
    uids = {}
    for number, (name, options) in enumerate(cases.items()):
        data, uids[name] = pixel_file(number, **options)
        (source / (name + '.dcm')).write_bytes(data)
    # The package has no RLE decoder.
    (source / 'rle.dcm').write_bytes(pixel_file(99, [bytes(64)], syntax='1.2.840.10008.1.2.5')[0])
    rejected = {'overlay.dcm': 'PIXEL_VERIFY_FAILED', 'rle.dcm': 'SOURCE_SYNTAX_UNSUPPORTED'}
    written = sorted(name + '.dcm' for name in uids if name != 'overlay')
    proc = subprocess.run(command + ['transcode', str(source), '--to', 'jxl-lossless', '-o', str(target),
                                     '--home', str(pkg.home), '--format', 'json'],
                          capture_output=True, timeout=90, env=pkg.env)
    reply = json.loads(proc.stdout)
    if disabled:
        check(proc.returncode == 2 and reply['error']['code'] == 'CODEC_UNAVAILABLE' and not target.exists(), reply)
    else:
        result = reply['result']
        check(proc.returncode == 1 and (result['succeeded'], result['skipped'], result['failed']) == (7, 0, 2), reply)
        check({Path(f['path']).name: f['code'] for f in result['failures']} == rejected, reply)
        check(sorted(p.name for p in target.iterdir()) == written, list(target.iterdir()))
        for name in (n for n in uids if n != 'overlay'):
            data = (target / (name + '.dcm')).read_bytes()
            check(JXL_LOSSLESS.encode() in data[:1024] and uids[name].encode() in data, name)
            colour = b'RGB ' if name.startswith('rgb') else b'MONOCHROME2 '
            check(struct.pack('<HH2sH', 40, 4, b'CS', len(colour)) + colour in data, (name, 'colour label'))
            check(preview(name + '-jxl', data) == preview(name, (source / (name + '.dcm')).read_bytes()),
                  (name, 'PNG mismatch'))
    log(transferSyntax=JXL_LOSSLESS, command='transcode', nativeLibrary=not disabled, status='PASS')


def codecs(pkg, disabled):
    make = runpy.run_path(str(Path(__file__).with_name('phase2-smoke.py')))['synthetic_ct']
    command = pkg.cmd
    if disabled:
        java = pkg.app / ('runtime/bin/java.exe' if os.name == 'nt' else 'runtime/bin/java')
        command = [str(java), '-Djava.library.path=' + str(pkg.home), '-Dorg.sqlite.lib.path=' +
                   str(pkg.app / 'lib/native'), '-cp', str(pkg.app / 'lib/*'), 'io.dcmknife.cli.Main']
    proc = subprocess.Popen(command + ['ui', '--no-open', '--format', 'json', '--home', str(pkg.home)],
                            stdout=subprocess.PIPE, env=pkg.env)
    try:
        url = json.loads(proc.stdout.readline())['result']['url']
        opener = build_opener(ProxyHandler({}))

        def preview(name, data):
            path = pkg.home / (name + '.dcm')
            path.write_bytes(data)
            with opener.open(url + '/api/files/thumbnail?' + urlencode({'path': path}), timeout=20) as response:
                png = response.read()
                check(png.startswith(b'\x89PNG'), name)
                return png

        reference = preview('native', make(bits=16)[0])
        for suffix, frame in FRAMES.items():
            ts = '1.2.840.10008.1.2.4.' + suffix
            data = make(ts, base64.b64decode(frame), 16)[0]
            try:
                png = preview(suffix, data)
            except HTTPError as exc:
                error = json.load(exc)
                check(disabled and exc.code == 422 and error['code'] == 'PREVIEW_UNSUPPORTED', error)
            else:
                check(not disabled and png == reference, (ts, 'PNG mismatch or unexpected codec'))
            log(transferSyntax=ts, nativeLibrary=not disabled, status='PASS')
        check(preview('after', make(bits=16)[0]) == reference, 'uncompressed preview regression')
        transcode(pkg, command, disabled, preview)
    finally:
        proc.kill()
        proc.wait(timeout=15)
        proc.stdout.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('archive', type=Path)
    parser.add_argument('--scale', action='store_true', help='Generate 100000 instances instead of 12')
    parser.add_argument('--codecs', action='store_true', help='Check lossless codecs, JPEG XL transcoding and missing-library fallback')
    args = parser.parse_args()
    archive = args.archive.resolve()
    with tempfile.TemporaryDirectory(prefix=folder_prefix('QR 测试 ', 'qr smoke '), dir=archive.parent if os.name == 'nt' else None) as tmp:
        package = Package(archive, Path(tmp))
        if args.codecs:
            codecs(package, False)
            codecs(package, True)
        else:
            exercise(package, args.scale)
