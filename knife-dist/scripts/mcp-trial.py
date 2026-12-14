"""Drive `dcmknife mcp` from a package ZIP over stdio like a real MCP client. Requires Python 3.11+ (stdlib only)
and the ZIP's SHA-256 sidecar. Prints one JSON line per stage and exits non-zero on failure.

Run with:  python -B knife-dist/scripts/mcp-trial.py knife-dist/target/dcmknife-<version>-<platform>.zip
"""
import sys

sys.dont_write_bytecode = True

import argparse
import json
import os
from pathlib import Path
import queue
import runpy
import socket
import subprocess
import tempfile
import threading
import time

# Package extraction, the launcher command and the ASCII-folder fallback come from phase3-smoke.py.
SMOKE = runpy.run_path(str(Path(__file__).with_name('phase3-smoke.py')))
check, log, Package, folder_prefix = SMOKE['check'], SMOKE['log'], SMOKE['Package'], SMOKE['folder_prefix']

PROTOCOL = '2025-06-18'
LABEL = '以下为 Agent 提供的参数，仅供核对：'


class Client:
    """A minimal MCP client: requests by id, answers server-sent elicitation/create with a callback."""

    def __init__(self, cmd, env):
        self.proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                     env=env)
        self.messages = queue.Queue()
        self.lines = []
        self.next_id = 0
        self.on_elicit = None
        self.elicitations = []
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()

    def _read(self):
        try:
            for line in self.proc.stdout:
                self.lines.append(line)
                self.messages.put(json.loads(line))
        finally:
            self.messages.put(None)

    def send(self, message):
        self.proc.stdin.write((json.dumps(message, ensure_ascii=False) + '\n').encode('utf-8'))
        self.proc.stdin.flush()

    def start(self, method, params):
        self.next_id += 1
        self.send({'jsonrpc': '2.0', 'id': self.next_id, 'method': method, 'params': params})
        return self.next_id

    def wait(self, id_, timeout=120):
        deadline = time.monotonic() + timeout
        while True:
            remaining = deadline - time.monotonic()
            check(remaining > 0, ('no response', id_))
            try:
                msg = self.messages.get(timeout=remaining)
            except queue.Empty:
                continue
            check(msg is not None, ('mcp closed stdout', id_))
            if msg.get('method') == 'elicitation/create' and 'id' in msg:
                self.elicitations.append(msg['params'])
                check(self.on_elicit is not None, ('unexpected elicitation', msg))
                self.send({'jsonrpc': '2.0', 'id': msg['id'], 'result': self.on_elicit(msg['params'])})
            elif msg.get('id') == id_ and 'method' not in msg:
                check('error' not in msg, msg)
                return msg['result']

    def request(self, method, params, timeout=120):
        return self.wait(self.start(method, params), timeout)

    def call(self, name, arguments, ok=True, timeout=120):
        result = self.request('tools/call', {'name': name, 'arguments': arguments}, timeout)
        if ok is not None:
            check(result['isError'] != ok, (name, result['structuredContent']))
        return result

    def close(self):
        self.proc.stdin.close()
        rc = self.proc.wait(timeout=40)
        self.reader.join(10)
        check(rc == 0, ('mcp exit code', rc))
        check(all(json.loads(line)['jsonrpc'] == '2.0' and not line.endswith(b'\r\n') for line in self.lines),
              'stdout carried a non JSON-RPC line')

    def kill(self):
        if self.proc.poll() is None:
            self.proc.kill()
            self.proc.wait(timeout=10)


def initialize(client):
    init = client.request('initialize', {'protocolVersion': PROTOCOL, 'capabilities': {'elicitation': {}},
                                         'clientInfo': {'name': 'mcp-trial', 'version': '1'}})
    check(init['protocolVersion'] == PROTOCOL, init)
    client.send({'jsonrpc': '2.0', 'method': 'notifications/initialized'})
    tools = client.request('tools/list', {})['tools']
    check(len(tools) > 0, 'no tools')
    check(all(isinstance(t.get('inputSchema'), dict) and t['inputSchema'].get('type') == 'object' for t in tools),
          [t['name'] for t in tools if not isinstance(t.get('inputSchema'), dict)])
    log(stage='initialize', protocolVersion=init['protocolVersion'], server=init['serverInfo'],
        instructions=bool(init.get('instructions')), tools=len(tools), status='PASS')


def generate(client, output, count):
    gen = client.call('gen', {'template': 'builtin:CT', 'output': str(output), 'instances': str(count),
                              'patient_id': 'TRIALPID', 'patient_name': 'Trial^Patient'})
    result = gen['structuredContent']['result']
    check(result['succeeded'] == count and not result['failed'], result)
    files = sorted(output.glob('*.dcm'))
    check(len(files) == count, files)
    return files


def start_receiver(client, aet, directory):
    started = client.call('scp_store_start', {'aet': aet, 'port': '0', 'bind': '127.0.0.1', 'dir': str(directory)})
    # A slow start can return a live service before its listening port is known.
    state = started['structuredContent']
    deadline = time.monotonic() + 20
    while state['running'] and not state.get('port') and time.monotonic() < deadline:
        time.sleep(0.25)
        state = client.call('scp_store_status', {})['structuredContent']
    check(state['running'] and state.get('port'), state)
    return state['port']


def production(client, root):
    files = generate(client, root / 'prod-in', 1)
    port = start_receiver(client, 'PROD', root / 'prod-recv')
    node = 'trial-prod'
    client.call('node_add', {'name': node, 'address': f'PROD@127.0.0.1:{port}', 'production': True})
    store = {'node': f'PROD@127.0.0.1:{port}', 'paths': [str(files[0])]}

    def accept(params):
        message = params['message']
        check(node in message and f'127.0.0.1:{port}' in message and LABEL in message, message)
        check(message.index(LABEL) > message.index(node), message)
        check(params['requestedSchema']['properties']['confirm']['type'] == 'boolean', params)
        return {'action': 'accept', 'content': {'confirm': True}}

    client.on_elicit = accept
    accepted = client.call('store', store)['structuredContent']['result']
    check(accepted['succeeded'] == 1, accepted)
    check(len(client.elicitations) == 1, client.elicitations)
    commitment = client.call('commit', {**store, 'report_timeout': '10'})['structuredContent']['result']
    check(commitment['actionStatus'] == '0x0000' and commitment['report']['succeeded'] == 1
          and commitment['report']['failed'] == 0, commitment)
    check(len(client.elicitations) == 2 and 'commit' in client.elicitations[-1]['message'], client.elicitations)

    client.on_elicit = lambda params: {'action': 'decline'}
    declined = client.call('store', store, ok=False)['structuredContent']['error']
    check(declined['code'] == 'CONFIRMATION_REQUIRED', declined)
    check(len(client.elicitations) == 3, client.elicitations)
    client.on_elicit = None

    stopped = client.call('scp_store_stop', {})['structuredContent']['result']
    check(stopped['filesStored'] == 1 and stopped['commitRequests'] == 1, stopped)
    log(stage='production-confirmation', node=node, accepted=accepted['succeeded'], declinedCode=declined['code'],
        committed=commitment['report']['succeeded'], receivedByProduction=stopped['filesStored'], status='PASS')


def cancellation(client):
    """A peer that accepts TCP but never answers A-ASSOCIATE-RQ keeps echo waiting (10 s association timeout)."""
    silent = socket.create_server(('127.0.0.1', 0))
    held = []
    silent.settimeout(15)
    try:
        port = silent.getsockname()[1]
        id_ = client.start('tools/call', {'name': 'echo', 'arguments': {
            'node': f'SILENT@127.0.0.1:{port}', 'connect_timeout': '60', 'response_timeout': '120'}})
        held.append(silent.accept()[0])  # the call is now waiting for A-ASSOCIATE-AC
        time.sleep(0.5)
        client.send({'jsonrpc': '2.0', 'method': 'notifications/cancelled',
                     'params': {'requestId': id_, 'reason': 'mcp-trial'}})
        start = time.monotonic()
        version = client.call('version', {}, timeout=30)
        elapsed = time.monotonic() - start
        check(elapsed < 4, ('call after cancellation took', elapsed))
        time.sleep(0.5)
        check(not any(json.loads(line).get('id') == id_ for line in client.lines), 'cancelled call was answered')
        log(stage='cancellation', cancelledTool='echo', nextTool='version',
            nextResponseSeconds=round(elapsed, 3), version=version['structuredContent']['result'], status='PASS')
    finally:
        for s in held:
            s.close()
        silent.close()


def background_receive(client, root):
    files = generate(client, root / 'send', 3)
    port = start_receiver(client, 'RECV', root / 'recv')
    sent = client.call('store', {'node': f'RECV@127.0.0.1:{port}', 'paths': [str(root / 'send')]})
    check(sent['structuredContent']['result']['succeeded'] == len(files), sent['structuredContent'])
    deadline = time.monotonic() + 30
    while True:
        status = client.call('scp_store_status', {})
        stored = [e for e in status['structuredContent']['events'] if e.get('event') == 'file_stored']
        if len(stored) == len(files) or time.monotonic() > deadline:
            break
        time.sleep(0.5)
    check(len(stored) == len(files), status['structuredContent'])
    for event in stored:
        check(event.get('patientId') == '***', event)
        parts = event['path'].replace('\\', '/').split('/')
        check(parts[-4] == '***' and 'TRIALPID' not in event['path'], event['path'])
    check('TRIALPID' not in json.dumps(status, ensure_ascii=False), 'patient ID leaked in status')
    stopped = client.call('scp_store_stop', {})['structuredContent']['result']
    check(stopped['filesStored'] == len(files), stopped)
    log(stage='background-receive', port=port, fileStored=len(stored), patientId=stored[0]['patientId'],
        path=stored[0]['path'], filesStored=stopped['filesStored'], status='PASS')
    return files[0]


def masking(client, sample):
    dump = client.call('dump', {'paths': [str(sample)]})
    values = {tag.get('keyword'): tag.get('values') for tag in dump['structuredContent']['result']['dataset']}
    check(values.get('PatientName') == ['***'] and values.get('PatientID') == ['***'], values)
    check(dump.get('_meta', {}).get('dcmknife/masked'), dump.get('_meta'))
    check('Trial^Patient' not in json.dumps(dump, ensure_ascii=False), 'patient name leaked')
    log(stage='masking', PatientName=values['PatientName'], PatientID=values['PatientID'], status='PASS')


def trial(pkg):
    root = pkg.files  # the only --root; <home>/data is allowed as well
    client = Client(pkg.cmd + ['mcp', '--root', str(root), '--home', str(pkg.home)], pkg.env)
    try:
        initialize(client)
        production(client, root)
        cancellation(client)
        sample = background_receive(client, root)
        masking(client, sample)
        client.close()
    finally:
        client.kill()
        client.proc.stdout.close()
    log(status='PASS')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('archive', type=Path)
    args = parser.parse_args()
    archive = args.archive.resolve()
    try:
        with tempfile.TemporaryDirectory(prefix=folder_prefix('MCP 试用 ', 'mcp trial '),
                                         dir=archive.parent if os.name == 'nt' else None) as tmp:
            trial(Package(archive, Path(tmp)))
    except Exception as exc:
        log(status='FAIL', error=repr(exc))
        sys.exit(1)
