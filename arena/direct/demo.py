"""Run one scripted host against a real Java ArenaApi over loopback."""
import socket
import subprocess
import time
from host import Host


def run(classpath):
    host = Host()
    first = host.call("join")["round_id"]
    chart = "ab" * 32
    events = []

    def advance(reply):
        members = reply["members"]
        if len(members) != 2:
            return
        if not events:
            host.call("pick", round_id=first, sha256=chart, title="Demo")
            host.call("ready", round_id=first, sha256=chart)
            events.append("pick")
        elif events == ["pick"] and members[1]["exscore"] == 2:
            host.call("finish", round_id=first, exscore=0)
            events.append("score")
        elif reply["round_id"] != first and reply["phase"] == "loading":
            host.call("dnf", round_id=reply["round_id"])
            host.call("leave")
            events.append("cancel")

    with socket.socket() as listener:
        listener.bind(("localhost", 0))
        listener.listen(1)
        listener.settimeout(10)
        port = str(listener.getsockname()[1])
        peer = subprocess.Popen(["java", "-cp", classpath, "arena.DirectPeer", port])
        try:
            conn, _ = listener.accept()
            conn.settimeout(10)
            deadline = time.monotonic() + 30

            def check(reply):
                if time.monotonic() > deadline:
                    raise TimeoutError()
                advance(reply)

            host.serve(conn, check)
            if peer.wait(timeout=5) or events != ["pick", "score", "cancel"] or host.room.members:
                raise AssertionError("Direct test incomplete")
        finally:
            if peer.poll() is None:
                peer.kill()
                peer.wait()
    print("Direct OK: join, pick, countdown, live score, finish, rotate, cancel, leave")
