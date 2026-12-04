"""Run Inspector with a private stderr TTY so it accepts interactive OAuth."""
import errno
import os
import pty
import signal
import subprocess
import sys

master, terminal = pty.openpty()
try:
    child = subprocess.Popen(sys.argv[1:], stdin=subprocess.DEVNULL, stderr=terminal)
finally:
    os.close(terminal)

signal.signal(signal.SIGTERM, lambda *_: child.terminate())
try:
    while True:
        try:
            data = os.read(master, 8192)
        except OSError as error:
            if error.errno != errno.EIO:
                raise
            break
        if not data:
            break
        sys.stderr.buffer.write(data)
        sys.stderr.buffer.flush()
finally:
    os.close(master)

sys.exit(child.wait())
