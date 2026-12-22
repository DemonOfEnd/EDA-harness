"""Canonical EH-JSON/1 and evidence validation shared by the independent readers."""
from __future__ import annotations

from decimal import Decimal
import hashlib
import json
import re

ELECTRIC = "a4fabcedfb50cf8fb04d9e0f91be80c55c026f2f5c5b1214e493128f2b8e022c"
HASH = re.compile(r"[a-f0-9]{64}")


def require(ok, message):
    if not ok:
        raise ValueError(message)


def encode(value, depth=0):
    require(depth <= 64, "excessive JSON depth")
    if isinstance(value, dict):
        order = sorted(value, key=lambda x: x.encode("utf-16-be"))
        return "{" + ",".join(encode(k, depth+1) + ":" + encode(value[k], depth+1) for k in order) + "}"
    if isinstance(value, list):
        return "[" + ",".join(encode(x, depth+1) for x in value) + "]"
    if isinstance(value, Decimal):
        require(value.is_finite() and abs(value.as_tuple().exponent) <= 1024, "invalid decimal")
        if value == 0:
            return "0"
        number = format(value, "f")
        return number.rstrip("0").rstrip(".") if "." in number else number
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":"))


def digest(value):
    return hashlib.sha256(encode(value).encode("utf-8")).hexdigest()


def decode(raw):
    obj = json.loads(raw, parse_float=Decimal)
    require(encode(obj).encode() == raw, "noncanonical bytes, duplicate keys or invalid encoding")
    return obj


def engine_json(raw):
    """External JSON need not be canonical, but duplicate keys would make it ambiguous."""
    def unique(items):
        result = dict(items)
        require(len(result) == len(items), "duplicate key in engine output")
        return result
    return json.loads(raw, object_pairs_hook=unique)
