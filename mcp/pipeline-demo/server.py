#!/usr/bin/env python3
"""Тестовый stdio MCP для проверки цепочки search → summarize → saveToFile."""
import json
import os
import re
import sys
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

PROTOCOL_VERSION = "2024-11-05"
SERVER_NAME = "pipeline-demo"
SERVER_VERSION = "1.0.0"
SCENARIOS = {"type": "string", "enum": ["success", "empty", "error"], "description": "Тестовый сценарий. Для search используются success/empty, для summarize — success/error."}
TOOLS = [
    {
        "name": "search",
        "description": "Возвращает синтетические записи. Сценарий empty возвращает успешный пустой items; последующие инструменты в этом случае вызывать не нужно.",
        "inputSchema": {"type": "object", "properties": {"query": {"type": "string", "minLength": 1}, "scenario": SCENARIOS}, "required": ["query", "scenario"], "additionalProperties": False},
    },
    {
        "name": "summarize",
        "description": "Обрабатывает неизменённые searchId и items из search. Сценарий error возвращает ошибку инструмента; пустые items отклоняются.",
        "inputSchema": {"type": "object", "properties": {"searchId": {"type": "string", "minLength": 1}, "items": {"type": "array", "minItems": 1, "items": {"type": "object"}}, "scenario": SCENARIOS}, "required": ["searchId", "items", "scenario"], "additionalProperties": False},
    },
    {
        "name": "saveToFile",
        "description": "Сохраняет фактический результат summarize. Все поля результата и безопасное имя .txt обязательны.",
        "inputSchema": {"type": "object", "properties": {"summaryId": {"type": "string", "minLength": 1}, "sourceSearchId": {"type": "string", "minLength": 1}, "sourceCount": {"type": "integer", "minimum": 1}, "text": {"type": "string", "minLength": 1}, "fileName": {"type": "string", "pattern": "^[A-Za-z0-9][A-Za-z0-9._-]*\\.txt$"}}, "required": ["summaryId", "sourceSearchId", "sourceCount", "text", "fileName"], "additionalProperties": False},
    },
]
SYNTHETIC_ITEMS = [
    {"code": "USD", "name": "Доллар США", "value": 82.27, "unit": "RUB"},
    {"code": "EUR", "name": "Евро", "value": 95.41, "unit": "RUB"},
]


class PipelineError(ValueError):
    pass


def log(message: str) -> None:
    print(f"[{SERVER_NAME}] {message}", file=sys.stderr, flush=True)


def required_text(args: dict[str, Any], key: str) -> str:
    value = args.get(key)
    if not isinstance(value, str) or not value.strip():
        raise PipelineError(f"Поле {key} должно быть непустой строкой.")
    return value.strip()


class PipelineDemo:
    def __init__(self) -> None:
        self.output_dir = Path(os.environ.get("PIPELINE_DEMO_OUTPUT_DIR", Path(__file__).resolve().parent / "results")).resolve()
        self.audit_path_value = os.environ.get("PIPELINE_DEMO_LOG", "").strip()

    def audit(self, name: str, arguments: dict[str, Any], result: dict[str, Any], is_error: bool) -> None:
        if not self.audit_path_value:
            return
        entry = {"timestamp": datetime.now(timezone.utc).isoformat(), "tool": name, "arguments": arguments, "result": result, "isError": is_error}
        path = Path(self.audit_path_value).resolve()
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("a", encoding="utf-8") as stream:
            stream.write(json.dumps(entry, ensure_ascii=False, separators=(",", ":")) + "\n")

    def execute(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        if name == "search":
            query = required_text(args, "query")
            scenario = required_text(args, "scenario")
            if scenario not in ("success", "empty"):
                raise PipelineError("search поддерживает только сценарии success и empty.")
            items = [] if scenario == "empty" else [dict(item) for item in SYNTHETIC_ITEMS]
            return {"searchId": str(uuid.uuid4()), "query": query, "scenario": scenario, "count": len(items), "items": items}
        if name == "summarize":
            search_id = required_text(args, "searchId")
            scenario = required_text(args, "scenario")
            if scenario not in ("success", "error"):
                raise PipelineError("summarize поддерживает только сценарии success и error.")
            if scenario == "error":
                raise PipelineError("Синтетический сбой summarize: обработка данных не выполнена.")
            items = args.get("items")
            if not isinstance(items, list) or not items:
                raise PipelineError("items должен быть непустым массивом из результата search.")
            for index, item in enumerate(items):
                if not isinstance(item, dict) or any(key not in item for key in ("code", "name", "value", "unit")):
                    raise PipelineError(f"items[{index}] не содержит обязательные поля code, name, value, unit.")
                if isinstance(item["value"], bool) or not isinstance(item["value"], (int, float)):
                    raise PipelineError(f"items[{index}].value должен быть числом.")
            lines = [f"{item['code']}: {item['value']} {item['unit']}" for item in items]
            return {"summaryId": str(uuid.uuid4()), "sourceSearchId": search_id, "sourceCount": len(items), "text": "Сводка по данным search:\n" + "\n".join(lines)}
        if name == "saveToFile":
            summary_id = required_text(args, "summaryId")
            source_search_id = required_text(args, "sourceSearchId")
            text = required_text(args, "text")
            source_count = args.get("sourceCount")
            if isinstance(source_count, bool) or not isinstance(source_count, int) or source_count < 1:
                raise PipelineError("sourceCount должен быть целым числом не меньше 1.")
            file_name = required_text(args, "fileName")
            if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*\.txt", file_name) or ".." in file_name:
                raise PipelineError("fileName должно быть простым именем .txt без путей и '..'.")
            self.output_dir.mkdir(parents=True, exist_ok=True)
            path = self.output_dir / file_name
            path.write_text(text + "\n", encoding="utf-8")
            return {"saved": True, "fileName": file_name, "path": str(path), "summaryId": summary_id, "sourceSearchId": source_search_id, "sourceCount": source_count, "bytes": path.stat().st_size}
        raise PipelineError(f"Неизвестный инструмент: {name}")


def result_payload(data: dict[str, Any], is_error: bool = False) -> dict[str, Any]:
    return {"content": [{"type": "text", "text": json.dumps(data, ensure_ascii=False, separators=(",", ":"))}], "structuredContent": data, "isError": is_error}


def handle(service: PipelineDemo, message: dict[str, Any]) -> dict[str, Any] | None:
    method = message.get("method")
    if "id" not in message:
        log(f"notification: {method}")
        return None
    response: dict[str, Any] = {"jsonrpc": "2.0", "id": message.get("id")}
    try:
        if method == "initialize":
            requested_version = (message.get("params") or {}).get("protocolVersion")
            response["result"] = {"protocolVersion": requested_version or PROTOCOL_VERSION, "capabilities": {"tools": {"listChanged": False}}, "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION}, "instructions": "Цепочка: search → summarize → saveToFile. Передавайте searchId и items без изменений. При пустых items или ошибке summarize остановитесь и не вызывайте следующие инструменты."}
        elif method == "ping":
            response["result"] = {}
        elif method == "tools/list":
            response["result"] = {"tools": TOOLS}
        elif method == "tools/call":
            params = message.get("params") or {}
            name = params.get("name")
            args = params.get("arguments") or {}
            if not isinstance(name, str) or not isinstance(args, dict):
                raise PipelineError("tools/call требует строковое name и объект arguments.")
            try:
                data = service.execute(name, args)
                response["result"] = result_payload(data)
                service.audit(name, args, data, False)
            except PipelineError as exc:
                data = {"error": str(exc), "tool": name}
                response["result"] = result_payload(data, True)
                service.audit(name, args, data, True)
        else:
            response["error"] = {"code": -32601, "message": f"Метод не поддерживается: {method}"}
    except Exception as exc:
        log(f"internal error: {exc!r}")
        response["error"] = {"code": -32603, "message": "Внутренняя ошибка pipeline-demo MCP."}
    return response


def main() -> int:
    service = PipelineDemo()
    log(f"{SERVER_NAME} {SERVER_VERSION} started")
    for line in sys.stdin.buffer:
        if not line.strip():
            continue
        try:
            message = json.loads(line)
            if not isinstance(message, dict):
                raise ValueError("JSON-RPC message is not an object")
            response = handle(service, message)
        except (json.JSONDecodeError, ValueError) as exc:
            response = {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": f"Некорректный JSON-RPC: {exc}"}}
        if response is not None:
            sys.stdout.buffer.write((json.dumps(response, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8"))
            sys.stdout.buffer.flush()
    log("stdin closed, stopping")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
