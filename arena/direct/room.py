"""Single-process Arena coordinator. All deadlines returned on the wire are UTC epoch ms."""

import re
import time
import uuid
from dataclasses import dataclass
from threading import Lock
from typing import Optional


class Conflict(Exception):
    """Requested transition is incompatible with the current round or the caller's role."""


@dataclass
class Member:
    id: str
    name: str
    last_seen: int
    ready: bool = False
    exscore: int = 0
    finished: bool = False
    dnf: bool = False

    def public(self):
        return {"id": self.id, "name": self.name, "ready": self.ready,
                "exscore": self.exscore, "finished": self.finished, "dnf": self.dnf}

    def reset(self):
        self.ready = self.finished = self.dnf = False
        self.exscore = 0


def clock_ms():
    return time.time_ns() // 1_000_000


class Room:
    capacity = 8
    heartbeat_timeout_ms = 45_000
    loading_timeout_ms = 180_000
    countdown_ms = 4_000
    # Hard bound for a client that keeps polling after losing its game state.
    playing_timeout_ms = 3_600_000

    def __init__(self, clock=clock_ms):
        self.clock = clock
        self.lock = Lock()
        self.members = {}
        self.round_id = uuid.uuid4().hex
        self.phase = "picking"
        self.picker_id: Optional[str] = None
        self.chart = None
        self.picked_at_ms = self.start_at_ms = None
        self.successors = []

    def _reset_round(self):
        # Save join order at pick time so the correct successor also wins if the
        # original picker left during play.
        self.picker_id = next((uid for uid in self.successors if uid in self.members),
                              next(iter(self.members), None))
        self.round_id = uuid.uuid4().hex
        self.chart = self.start_at_ms = self.picked_at_ms = None
        self.phase = "picking"
        self.successors = []
        for member in self.members.values():
            member.reset()

    def _rotate_from(self, uid):
        ids = list(self.members)
        index = ids.index(uid) + 1
        return ids[index:] + ids[:index]

    def _remove(self, ids):
        if not ids:
            return
        if self.phase == "picking" and self.picker_id in ids:
            self.successors = self._rotate_from(self.picker_id)
        for uid in ids:
            self.members.pop(uid)
        if (self.phase in ("loading", "countdown")
                or (self.phase == "picking" and self.picker_id in ids)
                or (self.phase == "playing" and all(m.finished for m in self.members.values()))):
            self._reset_round()

    def _advance(self, now):
        if self.phase == "countdown" and now >= self.start_at_ms:
            self.phase = "playing"
        self._remove([uid for uid, m in self.members.items()
                      if now - m.last_seen >= self.heartbeat_timeout_ms])
        if (self.phase == "loading" and now - self.picked_at_ms >= self.loading_timeout_ms
                or self.phase == "playing" and now - self.start_at_ms >= self.playing_timeout_ms):
            self._reset_round()

    def _snapshot(self, uid, now):
        return {"self_id": uid, "round_id": self.round_id, "phase": self.phase,
                "picker_id": self.picker_id, "chart": dict(self.chart) if self.chart else None,
                "start_at_ms": self.start_at_ms, "server_time_ms": now,
                "members": [member.public() for member in self.members.values()]}

    def request(self, uid, name, action, body):
        with self.lock:
            now = self.clock()
            self._advance(now)
            member = self.members.get(uid)
            if member:
                member.last_seen = now
                member.name = name
            if action == "join" and not member:
                if self.phase != "picking":
                    raise Conflict("Wait for this round to finish")
                if len(self.members) >= self.capacity:
                    raise Conflict("Arena is full")
                self.members[uid] = Member(uid, name, now)
                if self.picker_id is None:
                    self.picker_id = uid
            elif action == "leave" and member:
                self._remove([uid])
            elif action not in ("state", "join", "leave"):
                if not member:
                    raise Conflict("Join Arena first")
                if body.get("round_id") != self.round_id:
                    raise Conflict("Round has changed")
                self._round_action(action, body, member, now)
            return self._snapshot(uid, now)

    def _round_action(self, action, body, member, now):
        if action == "pick":
            if member.id != self.picker_id:
                raise Conflict("It is another player's turn")
            if self.phase != "picking":
                if self.chart["sha256"] == body["sha256"]:
                    return  # Duplicate request after a lost response.
                raise Conflict("A chart has already been picked")
            if len(self.members) < 2:
                raise Conflict("At least two players must join")
            self.chart = {"sha256": body["sha256"], "title": body["title"]}
            self.successors = self._rotate_from(member.id)
            self.picked_at_ms = now
            self.phase = "loading"
        elif action == "ready":
            if not self.chart or self.chart["sha256"] != body["sha256"]:
                raise Conflict("Ready chart does not match the selected chart")
            if member.ready:
                return
            if self.phase != "loading":
                raise Conflict("Chart is not loading")
            member.ready = True
            if all(m.ready for m in self.members.values()):
                self.start_at_ms = now + self.countdown_ms
                self.phase = "countdown"
        elif action == "dnf" and self.phase in ("loading", "countdown"):
            self._reset_round()
        elif action in ("score", "finish", "dnf"):
            if self.phase != "playing":
                raise Conflict("Round is not in play")
            if member.finished:
                return
            if action != "dnf":
                member.exscore = max(member.exscore, body["exscore"])
            if action != "score":
                member.finished = True
                member.dnf = action == "dnf"
                if all(m.finished for m in self.members.values()):
                    self._reset_round()
        else:
            raise Conflict("Unknown action")


def validate(action, data):
    """Return the typed action body, without trusting caller-provided identities."""
    fields = {
        "state": set(), "join": set(), "leave": set(), "pick": {"round_id", "sha256", "title"},
        "ready": {"round_id", "sha256"}, "score": {"round_id", "exscore"},
        "finish": {"round_id", "exscore"}, "dnf": {"round_id"},
    }
    if action not in fields or type(data) != dict or set(data) != fields[action]:
        raise ValueError("Invalid Arena request fields")
    if "round_id" in data and not (isinstance(data["round_id"], str)
                                   and re.fullmatch(r"[0-9a-f]{32}", data["round_id"])):
        raise ValueError("Invalid round ID")
    if "sha256" in data:
        if not (isinstance(data["sha256"], str) and re.fullmatch(r"[0-9a-fA-F]{64}", data["sha256"])):
            raise ValueError("Invalid SHA-256")
        data = dict(data, sha256=data["sha256"].lower())
    if "title" in data and not (isinstance(data["title"], str) and
                                1 <= len(data["title"].strip()) <= 512 and
                                all(c.isprintable() or c == "\u3000" for c in data["title"])):
        raise ValueError("Invalid chart title")
    if "exscore" in data and not (type(data["exscore"]) is int and 0 <= data["exscore"] <= 2_147_483_647):
        raise ValueError("Invalid EX score")
    return data
