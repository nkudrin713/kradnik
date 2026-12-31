"""Preload yt-dlp once. Fork each extraction to isolate plugins and CLI globals."""
import contextlib
import io
import json
import os
import struct
import sys

import yt_dlp


class Capture(io.StringIO):
    def __init__(self, limit):
        super().__init__()
        self.limit = limit
        self.truncated = False

    def write(self, text):
        if self.tell() + len(text) > self.limit:
            text = (self.getvalue() + text)[-self.limit:]
            self.seek(0)
            self.truncate()
            self.truncated = True
        return super().write(text)


def extract(request):
    args, limit = json.loads(request)
    out, err = Capture(limit), Capture(65536)
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        try:
            yt_dlp.main(args)
            code = 0
        except SystemExit as exit_status:
            code = exit_status.code or 0
    body, log = out.getvalue().encode(), err.getvalue().encode()
    reply.write(struct.pack(">iii??", code, len(body), len(log), out.truncated, err.truncated))
    reply.write(body)
    reply.write(log)
    reply.flush()


# Keep raw plugin output and subprocesses off the framed reply channel.
reply = os.fdopen(os.dup(1), "wb")
os.dup2(2, 1)
for line in sys.stdin.buffer:
    pid = os.fork()
    if pid == 0:
        os.dup2(os.open(os.devnull, os.O_RDONLY), 0)
        extract(line)
        os._exit(0)
    if os.waitpid(pid, 0)[1]:
        sys.exit(1)
