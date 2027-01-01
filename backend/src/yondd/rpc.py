"""JSON-RPC 2.0, as both ACP and our clients speak it."""

import json

INVALID_REQUEST = -32600
METHOD_NOT_FOUND = -32601
INVALID_PARAMS = -32602
INTERNAL_ERROR = -32603
AGENT_UNAVAILABLE = -32010
UNAUTHORIZED = -32011
IN_USE = -32012
NOT_FOUND = -32002  # ACP's "resource not found"


class RpcError(Exception):
    def __init__(self, code: int, message: str, data=None):
        super().__init__(message)
        self.code, self.message, self.data = code, message, data

    @classmethod
    def from_json(cls, error: dict) -> RpcError:
        return cls(error.get("code", INTERNAL_ERROR), error.get("message", "unknown error"), error.get("data"))

    def to_json(self) -> dict:
        error = {"code": self.code, "message": self.message}
        return error if self.data is None else error | {"data": self.data}


def dumps(message: dict) -> str:
    return json.dumps(message, ensure_ascii=False, separators=(",", ":"))


def request(id, method: str, params: dict) -> dict:
    return {"jsonrpc": "2.0", "id": id, "method": method, "params": params}


def notification(method: str, params: dict) -> dict:
    return {"jsonrpc": "2.0", "method": method, "params": params}


def result(id, value) -> dict:
    return {"jsonrpc": "2.0", "id": id, "result": value}


def error(id, exc: RpcError) -> dict:
    return {"jsonrpc": "2.0", "id": id, "error": exc.to_json()}
