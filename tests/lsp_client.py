"""Small stdio JSON-RPC client for tests; every wait has an overall deadline."""
import json
import queue
import subprocess
import threading
import time


class LspClient:
    def __init__(self, command, cwd):
        self.process = subprocess.Popen(command, cwd=cwd, stdin=subprocess.PIPE,
                                        stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.messages = queue.Queue()
        self.request_id = 0
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        try:
            while True:
                headers = {}
                while True:
                    line = self.process.stdout.readline()
                    if not line:
                        self.messages.put(EOFError('Language server stdout closed'))
                        return
                    if line == b'\r\n':
                        break
                    key, value = line.decode().split(':', 1)
                    headers[key.lower()] = value.strip()
                self.messages.put(json.loads(self.process.stdout.read(int(headers['content-length']))))
        except Exception as error:
            self.messages.put(error)

    def send(self, method, params=None, request_id=None):
        message = {'jsonrpc': '2.0', 'method': method}
        if params is not None:
            message['params'] = params
        if request_id is not None:
            message['id'] = request_id
        data = json.dumps(message).encode()
        self.process.stdin.write(f'Content-Length: {len(data)}\r\n\r\n'.encode() + data)
        self.process.stdin.flush()

    def receive(self, predicate, timeout=20):
        deadline = time.monotonic() + timeout
        while True:
            message = self.messages.get(timeout=max(0, deadline - time.monotonic()))
            if isinstance(message, Exception):
                raise message
            if predicate(message):
                return message

    def request(self, method, params=None):
        self.request_id += 1
        request_id = self.request_id
        self.send(method, params, request_id)
        response = self.receive(lambda m: m.get('id') == request_id)
        if 'error' in response:
            raise AssertionError(response['error'])
        return response['result']

    def diagnostics(self, uri):
        return self.receive(lambda m: m.get('method') == 'textDocument/publishDiagnostics'
                            and m['params']['uri'] == uri)['params']['diagnostics']

    def open(self, uri, text):
        self.send('textDocument/didOpen', {'textDocument': {
            'uri': uri, 'languageId': 'aurora', 'version': 1, 'text': text}})

    def __enter__(self):
        return self

    def __exit__(self, *error):
        try:
            if error[0] is None:
                self.request('shutdown')
                self.send('exit')
                if self.process.wait(timeout=10) != 0:
                    raise AssertionError('Language server exited unsuccessfully')
        finally:
            if self.process.poll() is None:
                self.process.kill()
                self.process.wait()
            self.process.stdin.close()
            self.process.stdout.close()
            self.process.stderr.close()
