"""Verify C-CANCEL and retry against the packaged QR SCP using only synthetic files."""
import argparse
import json
from pathlib import Path
import runpy
import subprocess
import tempfile
import time
from urllib.request import build_opener, ProxyHandler, Request


def exercise(pkg, url, instances, move):
    opener = build_opener(ProxyHandler({}))

    def api(path, body=None):
        request = Request(url + '/api/' + path, None if body is None else json.dumps(body).encode(),
                          {'Content-Type': 'application/json', 'X-Dcmknife-Request': '1'})
        with opener.open(request, timeout=30) as response:
            return json.load(response)

    def wait(path, ready, timeout=120):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            state = api(path)
            if ready(state):
                return state
            if state.get('error'):
                raise RuntimeError(state['error'])
            time.sleep(.02)
        raise TimeoutError(path)

    def finished(task):
        return task['state'] != 'RUNNING'

    def check(ok, detail):
        if not ok:
            raise RuntimeError(detail)

    output = pkg.home / 'out'
    generated = api('tasks/gen', {'template': 'builtin:CT', 'studies': 2, 'series': 1,
                                  'instances': instances, 'outputDir': str(pkg.files)})
    task = wait('tasks/' + generated['id'], finished, 300)
    original = {p.name for p in pkg.files.glob('*.dcm')}
    check(task['state'] == 'SUCCEEDED' and len(original) == 2 * instances, 'incomplete generation')
    api('scp/qr/start', {'aet': 'TESTQR', 'port': 0, 'path': str(pkg.files)})
    qr = wait('scp/qr', lambda state: state.get('summary') and state['index']['done'])
    check(qr['index']['indexed'] == len(original), qr['index'])
    api('nodes', {'name': 'loopback', 'aet': 'TESTQR', 'host': '127.0.0.1',
                  'port': qr['summary']['port'], 'production': False})
    find = api('query/find', {'node': 'loopback', 'model': 'study-root', 'level': 'STUDY', 'keys': {}})
    check(find['count'] == 2, 'expected two studies')
    selection = {'queryId': find['queryId'], 'rows': [0, 1]}
    if move:
        dest = api('scp/store/start', {'aet': 'DEST', 'port': 0, 'path': str(output)})
        api('nodes', {'name': 'receiver', 'aet': 'DEST', 'host': '127.0.0.1',
                      'port': dest['summary']['port'], 'production': False})
        first = api('query/move', dict(selection, destinationAet='DEST'))
    else:
        first = api('query/get', dict(selection, outputDir=str(output)))

    def receiving(task):
        if finished(task):
            return True
        if move:
            return api('scp/store')['summary']['filesStored'] > 0
        return task['transfer']['received'] > 0

    path = 'tasks/' + first['id']
    active = wait(path, receiving)
    check(not finished(active) and active['done'] == 0, 'first study finished before cancellation')
    api(path + '/stop', {})
    stopped = wait(path, finished)
    check(stopped['state'] == 'STOPPED', stopped['state'])
    check(stopped['result'][0]['response']['finalStatus']['hex'] == '0xFE00', 'no cancel acknowledgement')
    check(stopped['transfer']['retryRows'] == [0, 1] and stopped['transfer']['unstarted'] == [1],
          'unexpected retry selection')
    retained = {p.name for p in output.rglob('*.dcm')}
    check(0 < len(retained) < instances and retained <= original, 'invalid files after cancellation')
    retried = api('query/retry', {'taskId': first['id']})
    done = wait('tasks/' + retried['id'], finished, 300)
    check(done['state'] == 'SUCCEEDED' and done['done'] == 2, done['state'])
    if move:
        stored = api('scp/store/stop', {})['summary']['filesStored']
        duplicates = stored - len(original)
    else:
        duplicates = done['transfer']['duplicates']
    check(duplicates == len(retained), 'duplicate count mismatch')
    actual = list(output.rglob('*.dcm'))
    check(len(actual) == len(original) and {p.name for p in actual} == original, 'UID set mismatch')
    api('scp/qr/stop', {})
    print(json.dumps({'operation': 'C-MOVE' if move else 'C-GET', 'cancel': '0xFE00',
                      'retained': len(retained), 'retriedRows': done['done'],
                      'duplicates': duplicates, 'finalFiles': len(actual), 'status': 'PASS'}))


def run(archive, instances, move):
    package = runpy.run_path(str(Path(__file__).with_name('phase3-smoke.py')))['Package']
    with tempfile.TemporaryDirectory(prefix='qr-retry-') as root:
        pkg = package(archive, Path(root))
        process = subprocess.Popen(pkg.cmd + ['ui', '--no-open', '--format', 'json', '--home', str(pkg.home)],
                                   stdout=subprocess.PIPE, env=pkg.env)
        try:
            startup = json.loads(process.stdout.readline())
            if not startup.get('ok'):
                raise RuntimeError(startup.get('error'))
            exercise(pkg, startup['result']['url'], instances, move)
        finally:
            if process.poll() is None:
                process.terminate()
            process.wait(timeout=15)
            process.stdout.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('archive', type=Path)
    parser.add_argument('--instances', type=int, default=500, help='Instances in each of two studies')
    parser.add_argument('--move', action='store_true', help='Use C-MOVE to a loopback Storage SCP instead of C-GET')
    args = parser.parse_args()
    if not 2 <= args.instances <= 50000:
        parser.error('--instances must be between 2 and 50000')
    run(args.archive.resolve(), args.instances, args.move)
