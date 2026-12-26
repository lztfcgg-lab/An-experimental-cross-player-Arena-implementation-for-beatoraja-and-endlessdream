"""Embedded two-player host. No external accounts or persistence."""
import json
from room import Room, Conflict, validate


class Host:
    def __init__(self):
        self.room = Room()
        self.room.capacity = 2

    def call(self, action, **data):
        return self.room.request("1", "Host", action, validate(action, data))

    def guest(self, frame):
        try:
            req = json.loads(frame)
            if not isinstance(req, dict) or set(req) != {"action", "data"}:
                raise ValueError()
            action = req["action"]
            body = validate(action, req["data"])
            return self.room.request("2", "Guest", action, body)
        except (TypeError, ValueError, RecursionError):
            return {"error": 400}
        except Conflict:
            return {"error": 409}

    def serve(self, connection, after_reply=None):
        """Run on a background thread. Only accept a single local guest."""
        try:
            with connection, connection.makefile("rb") as stream:
                while True:
                    frame = stream.readline(8192)
                    if not frame:
                        return
                    if not frame.endswith(b"\n"):
                        raise ValueError("Invalid frame length")
                    reply = self.guest(frame)
                    connection.sendall(json.dumps(reply).encode() + b"\n")
                    if after_reply:
                        after_reply(reply)
        finally:
            self.room.request("2", "Guest", "leave", {})
