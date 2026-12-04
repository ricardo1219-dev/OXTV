import base64
import json
import os
import struct
import sys
import tempfile
import time
from inspect import isawaitable, iscoroutine
from pathlib import Path
from threading import Lock
from urllib.parse import urlsplit
from urllib.request import url2pathname

from runtime.loader import Runtime, SourceNotFoundError

# Keep the protocol separate from spider output, including writes from extension modules.
wire = os.fdopen(os.dup(1), "wb")
os.dup2(2, 1)
commands = sys.stdin.buffer
limit = 24 * 1024 * 1024
host_lock = Lock()
active_call = False


def receive():
    length = commands.read(4)
    if not length:
        raise EOFError
    size = struct.unpack("!I", length)[0]
    if size > limit:
        raise ValueError("Python bridge message is too large")
    return json.loads(commands.read(size))


def send(message):
    data = json.dumps(message, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode()
    if len(data) > limit:
        raise ValueError("Python bridge message is too large")
    wire.write(struct.pack("!I", len(data)))
    wire.write(data)
    wire.flush()


def host(method, *args, session=None):
    with host_lock:
        if not active_call:
            raise RuntimeError("Python host operations require an active spider call")
        request = {"host": method, "args": args}
        if session is not None:
            request["session"] = session
        send(request)
        result = receive()
    if "error" in result:
        raise OSError(result["error"])
    return result["value"]


class Stream:
    def __init__(self, result):
        self.handle = result["stream"]
        self.code = result["code"]
        self.headers = result["headers"]
        self.contentType = result["contentType"]

    def read(self, size=65536):
        data = host("read", self.handle, size)
        return None if data is None else base64.b64decode(data)

    def close(self):
        host("closeStream", self.handle)

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()


class Net:
    def __init__(self, user_agent, session_id=None):
        self.user_agent = user_agent
        self.session_id = session_id
        self.closed = False

    def request_host(self, method, *args):
        if self.closed:
            raise RuntimeError("Python network session is closed")
        return host(method, *args, session=self.session_id)

    def session(self):
        return Net(self.user_agent, self.request_host("session"))

    def close(self):
        if not self.closed:
            if self.session_id is not None:
                self.request_host("closeSession")
            self.closed = True

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()

    def req(self, url, options=None):
        options = dict(options or {})
        if isinstance(options.get("body"), (bytes, bytearray)):
            options["body"] = list(options["body"])
        result = self.request_host("request", url, options)
        mode = options.get("buffer", 0)
        if "error" not in result and mode in (1, 3):
            data = base64.b64decode(result["content"])
            result["content"] = list(data) if mode == 1 else data
        return result

    def json(self, url, options=None):
        result = self.req(url, options)
        if "error" in result or not 200 <= result["code"] < 300:
            raise OSError(result.get("error", "HTTP " + str(result["code"])))
        return json.loads(result["content"])

    def stream(self, url, options=None):
        result = self.request_host("stream", url, options or {})
        result["stream"] = Stream(result)
        return result

    def openStream(self, url, options=None):
        return self.stream(url, options)["stream"]

    def getCookie(self, url):
        return self.request_host("getCookie", url)

    def setCookie(self, url, cookie):
        return self.request_host("setCookie", url, cookie)

    def getUserAgent(self):
        return self.user_agent

    def sleep(self, milliseconds):
        time.sleep(milliseconds / 1000)

    def batch(self, requests, limit=4):
        # ponytail: one outstanding host callback per worker; add multiplexing if batch throughput matters.
        return [self.req(item["url"], item.get("options")) for item in requests]


class Local:
    def __init__(self, directory):
        self.directory = Path(directory)

    def path(self, key):
        import hashlib

        return self.directory / hashlib.sha256(key.encode()).hexdigest()

    def get(self, key, default=None):
        try:
            return json.loads(self.path(key).read_bytes())
        except FileNotFoundError:
            return default

    def set(self, key, value):
        data = json.dumps(value, ensure_ascii=False, allow_nan=False).encode()
        with tempfile.NamedTemporaryFile(dir=self.directory, delete=False) as file:
            try:
                file.write(data)
                file.close()
                os.replace(file.name, self.path(key))
            finally:
                Path(file.name).unlink(missing_ok=True)

    def delete(self, key):
        self.path(key).unlink(missing_ok=True)


def synchronous(value):
    if isawaitable(value):
        if iscoroutine(value):
            value.close()
        raise TypeError("Python spider methods must be synchronous")
    return value


def start(options):
    source = options["api"]
    net = Net(options.get("userAgent", ""))

    def read(url):
        scheme = urlsplit(url).scheme
        if scheme in ("http", "https"):
            response = net.req(url, {"buffer": 3, "callTimeout": 10000})
            if response["code"] == 404:
                raise SourceNotFoundError("HTTP 404")
            if "error" in response or not 200 <= response["code"] < 300:
                raise OSError(response.get("error", "HTTP " + str(response["code"])))
            return response["content"]
        if scheme != "file" or urlsplit(source).scheme != "file":
            raise ValueError("Unsupported Python source URL")
        try:
            return Path(url2pathname(urlsplit(url).path)).read_bytes()
        except FileNotFoundError as error:
            raise SourceNotFoundError(error.errno, error.strerror, error.filename) from error

    runtime = Runtime(options["cache"], source, options["site"], read)
    runtime.proxy_url = options["proxy"]
    try:
        spider = runtime.create()
        spider.net = net
        spider.local = Local(options["storage"])
        spider.js = None
        spider.dialog = None
        runtime.prepare(spider)
        synchronous(spider.init(options["extend"]))
        return spider
    except BaseException:
        runtime.close()
        raise


def proxy_result(value):
    status, mime, body, *other = value
    result = {"status": status, "mime": mime, "headers": other[0] if other else {}}
    if isinstance(body, Stream):
        result["stream"] = body.handle
    elif isinstance(body, (bytes, bytearray)):
        result["data"] = base64.b64encode(body).decode("ascii")
    elif isinstance(body, str):
        result["text"] = body
    elif body is not None:
        raise TypeError("Proxy body must be text, bytes or a network stream")
    return result


def main():
    global active_call
    spider = None
    try:
        while True:
            command = receive()
            name = command["method"]
            with host_lock:
                active_call = True
            try:
                if name == "init":
                    spider = start(command["args"][0])
                    result = None
                elif name == "destroy":
                    if spider is not None:
                        synchronous(spider.destroy())
                    result = None
                else:
                    result = synchronous(getattr(spider, name)(*command["args"]))
                    if name == "proxy":
                        result = proxy_result(result)
                    elif not isinstance(result, (dict, list)) and not (name == "liveContent" and isinstance(result, str)):
                        raise TypeError("Python spider methods must return a dict or list")
                reply = {"value": result}
            except Exception as error:
                reply = {"error": str(error) or type(error).__name__}
            finally:
                with host_lock:
                    active_call = False
            send(reply)
            if name == "destroy":
                return
    except EOFError:
        pass
    finally:
        if spider is not None:
            spider.runtime.close()


if __name__ == "__main__":
    main()
