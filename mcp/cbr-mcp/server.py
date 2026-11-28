#!/usr/bin/env python3
"""Небольшой MCP-сервер Банка России. Только stdio и стандартная библиотека Python."""

from __future__ import annotations

import json
import os
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from datetime import date, timedelta
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from typing import Any, Callable

SERVER_NAME = "cbr-mcp"
SERVER_VERSION = "1.0.0"
PROTOCOL_VERSION = "2024-11-05"
DAILY_URL = "https://www.cbr.ru/scripts/XML_daily.asp"
KEY_RATE_URL = "https://www.cbr.ru/DailyInfoWebServ/DailyInfo.asmx"
TIMEOUT = max(3, min(60, int(os.environ.get("CBR_HTTP_TIMEOUT", "15"))))
DEBUG = os.environ.get("CBR_MCP_DEBUG", "").lower() in {"1", "true", "yes"}

TOOLS = [
    {
        "name": "get_exchange_rates",
        "description": "Получить официальные курсы иностранных валют к рублю РФ на дату. Дата — YYYY-MM-DD, по умолчанию сегодня.",
        "inputSchema": {
            "type": "object",
            "properties": {"date": {"type": "string", "format": "date", "description": "Дата курсов YYYY-MM-DD"}},
            "additionalProperties": False,
        },
    },
    {
        "name": "get_currency_rate",
        "description": "Получить курс одной валюты к рублю РФ с учётом номинала. Код: USD, EUR, CNY и т. п.; RUB тоже поддерживается.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "currency": {"type": "string", "description": "Буквенный ISO-код валюты, например USD"},
                "date": {"type": "string", "format": "date", "description": "Дата YYYY-MM-DD, по умолчанию сегодня"},
            },
            "required": ["currency"],
            "additionalProperties": False,
        },
    },
    {
        "name": "convert_currency",
        "description": "Пересчитать сумму между валютами по официальным курсам Банка России через RUB. Это не биржевой или банковский курс операции.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "amount": {"type": ["number", "string"], "description": "Положительная сумма"},
                "from": {"type": "string", "description": "Исходный ISO-код валюты"},
                "to": {"type": "string", "description": "Целевой ISO-код валюты"},
                "date": {"type": "string", "format": "date", "description": "Дата YYYY-MM-DD, по умолчанию сегодня"},
            },
            "required": ["amount", "from", "to"],
            "additionalProperties": False,
        },
    },
    {
        "name": "get_key_rate",
        "description": "Получить динамику ключевой ставки Банка России за период. По умолчанию — последние 30 календарных дней.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "from": {"type": "string", "format": "date", "description": "Начало периода YYYY-MM-DD"},
                "to": {"type": "string", "format": "date", "description": "Конец периода YYYY-MM-DD"},
            },
            "additionalProperties": False,
        },
    },
]


class CbrError(Exception):
    """Ожидаемая ошибка, которую можно безопасно показать вызывающей стороне."""


def log(message: str) -> None:
    if DEBUG:
        print(f"[cbr-mcp] {message}", file=sys.stderr, flush=True)


def parse_date(value: Any, default: date | None = None) -> date:
    if value is None or str(value).strip() == "":
        if default is not None:
            return default
        raise CbrError("Укажите дату в формате YYYY-MM-DD.")
    try:
        return date.fromisoformat(str(value).strip())
    except ValueError as exc:
        raise CbrError(f"Некорректная дата «{value}». Используйте YYYY-MM-DD.") from exc


def decimal_text(value: Decimal, places: str = "0.0001") -> str:
    result = format(value.quantize(Decimal(places), rounding=ROUND_HALF_UP).normalize(), "f")
    return result if result != "-0" else "0"


class CbrClient:
    def __init__(self, fetch: Callable[[str, bytes | None, dict[str, str]], bytes] | None = None):
        self._fetch = fetch or self._http_fetch
        self._rates_cache: dict[str, tuple[float, dict[str, Any]]] = {}
        self._cache_lock = threading.Lock()

    @staticmethod
    def _http_fetch(url: str, body: bytes | None, headers: dict[str, str]) -> bytes:
        request = urllib.request.Request(url, data=body, headers={"User-Agent": "cbr-mcp/1.0", **headers})
        try:
            with urllib.request.urlopen(request, timeout=TIMEOUT) as response:
                return response.read()
        except urllib.error.HTTPError as exc:
            raise CbrError(f"ЦБ РФ вернул HTTP {exc.code}. Попробуйте другую дату или повторите позже.") from exc
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            raise CbrError("Не удалось обратиться к ЦБ РФ. Проверьте сеть или повторите запрос позже.") from exc

    def rates(self, requested: date) -> dict[str, Any]:
        key = requested.isoformat()
        with self._cache_lock:
            cached = self._rates_cache.get(key)
            if cached and time.monotonic() - cached[0] < 300:
                return cached[1]
        query = urllib.parse.urlencode({"date_req": requested.strftime("%d/%m/%Y")})
        raw = self._fetch(f"{DAILY_URL}?{query}", None, {"Accept": "application/xml"})
        try:
            root = ET.fromstring(raw)
        except ET.ParseError as exc:
            raise CbrError("ЦБ РФ вернул некорректный XML с курсами валют.") from exc
        if root.tag != "ValCurs":
            raise CbrError("ЦБ РФ вернул неожиданный документ вместо курсов валют.")
        actual_date = root.attrib.get("Date", requested.strftime("%d.%m.%Y"))
        currencies: dict[str, Any] = {
            "RUB": {"code": "RUB", "numericCode": "643", "name": "Российский рубль", "nominal": 1, "value": "1", "unitRate": "1"}
        }
        for item in root.findall("Valute"):
            code = (item.findtext("CharCode") or "").strip().upper()
            try:
                nominal = int((item.findtext("Nominal") or "").strip())
                value = Decimal((item.findtext("Value") or "").strip().replace(",", "."))
                unit_rate_text = (item.findtext("VunitRate") or "").strip().replace(",", ".")
                unit_rate = Decimal(unit_rate_text) if unit_rate_text else value / nominal
            except (ValueError, InvalidOperation, ZeroDivisionError) as exc:
                raise CbrError(f"ЦБ РФ вернул некорректный курс для {code or 'неизвестной валюты'}.") from exc
            if not code or nominal <= 0 or value <= 0:
                raise CbrError(f"ЦБ РФ вернул неполные данные для {code or 'неизвестной валюты'}.")
            currencies[code] = {
                "code": code,
                "numericCode": (item.findtext("NumCode") or "").strip(),
                "name": (item.findtext("Name") or "").strip(),
                "nominal": nominal,
                "value": decimal_text(value),
                "unitRate": decimal_text(unit_rate, "0.00000001"),
            }
        result = {"requestedDate": key, "date": actual_date, "base": "RUB", "currencies": currencies}
        with self._cache_lock:
            self._rates_cache[key] = (time.monotonic(), result)
        return result

    def key_rate(self, start: date, end: date) -> dict[str, Any]:
        envelope = f'''<?xml version="1.0" encoding="utf-8"?>
<soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/">
  <soap:Body><KeyRate xmlns="http://web.cbr.ru/"><fromDate>{start.isoformat()}</fromDate><ToDate>{end.isoformat()}</ToDate></KeyRate></soap:Body>
</soap:Envelope>'''.encode("utf-8")
        raw = self._fetch(KEY_RATE_URL, envelope, {
            "Content-Type": "text/xml; charset=utf-8",
            "SOAPAction": "http://web.cbr.ru/KeyRate",
            "Accept": "application/xml",
        })
        try:
            root = ET.fromstring(raw)
        except ET.ParseError as exc:
            raise CbrError("ЦБ РФ вернул некорректный XML с ключевой ставкой.") from exc
        fault = next((node for node in root.iter() if node.tag.rsplit("}", 1)[-1] == "Fault"), None)
        if fault is not None:
            message = next((node.text for node in fault.iter() if node.tag.rsplit("}", 1)[-1] == "faultstring"), "Ошибка SOAP")
            raise CbrError(f"ЦБ РФ отклонил запрос ключевой ставки: {message}")
        points = []
        for node in root.iter():
            if node.tag.rsplit("}", 1)[-1] != "KR":
                continue
            values = {child.tag.rsplit("}", 1)[-1]: (child.text or "").strip() for child in node}
            try:
                point_date = date.fromisoformat(values["DT"][:10]).isoformat()
                rate = Decimal(values["Rate"].replace(",", "."))
            except (KeyError, ValueError, InvalidOperation) as exc:
                raise CbrError("ЦБ РФ вернул неожиданную запись ключевой ставки.") from exc
            points.append({"date": point_date, "rate": decimal_text(rate, "0.01")})
        points.sort(key=lambda point: point["date"])
        return {"from": start.isoformat(), "to": end.isoformat(), "count": len(points), "points": points}


def currency_code(value: Any) -> str:
    code = str(value or "").strip().upper()
    if len(code) != 3 or not code.isascii() or not code.isalpha():
        raise CbrError("Код валюты должен состоять из трёх латинских букв, например USD.")
    return code


def one_rate(dataset: dict[str, Any], code: str) -> dict[str, Any]:
    try:
        return dataset["currencies"][code]
    except KeyError as exc:
        raise CbrError(f"Валюта {code} не найдена в данных ЦБ РФ на {dataset['requestedDate']}.") from exc


def execute(client: CbrClient, name: str, args: dict[str, Any]) -> dict[str, Any]:
    if name == "get_exchange_rates":
        dataset = client.rates(parse_date(args.get("date"), date.today()))
        currencies = sorted(dataset["currencies"].values(), key=lambda item: item["code"])
        return {**{key: value for key, value in dataset.items() if key != "currencies"}, "count": len(currencies), "currencies": currencies}
    if name == "get_currency_rate":
        code = currency_code(args.get("currency"))
        dataset = client.rates(parse_date(args.get("date"), date.today()))
        return {"requestedDate": dataset["requestedDate"], "date": dataset["date"], "base": "RUB", "currency": one_rate(dataset, code)}
    if name == "convert_currency":
        try:
            amount = Decimal(str(args.get("amount")))
        except InvalidOperation as exc:
            raise CbrError("Сумма должна быть числом.") from exc
        if not amount.is_finite() or amount <= 0:
            raise CbrError("Сумма должна быть конечным положительным числом.")
        source, target = currency_code(args.get("from")), currency_code(args.get("to"))
        dataset = client.rates(parse_date(args.get("date"), date.today()))
        source_rate = Decimal(one_rate(dataset, source)["unitRate"])
        target_rate = Decimal(one_rate(dataset, target)["unitRate"])
        converted = amount * source_rate / target_rate
        return {
            "requestedDate": dataset["requestedDate"], "date": dataset["date"],
            "amount": decimal_text(amount), "from": source, "to": target,
            "result": decimal_text(converted, "0.01"),
            "calculation": f"{decimal_text(amount)} × {decimal_text(source_rate, '0.00000001')} / {decimal_text(target_rate, '0.00000001')}",
            "disclaimer": "Расчёт по официальным курсам ЦБ РФ; фактический курс операции может отличаться.",
        }
    if name == "get_key_rate":
        end = parse_date(args.get("to"), date.today())
        start = parse_date(args.get("from"), end - timedelta(days=30))
        if start > end:
            raise CbrError("Дата начала периода не может быть позже даты окончания.")
        if end - start > timedelta(days=3650):
            raise CbrError("Максимальный период одного запроса ключевой ставки — 10 лет.")
        return client.key_rate(start, end)
    raise CbrError(f"Неизвестный инструмент: {name}")


def result_payload(data: dict[str, Any], is_error: bool = False) -> dict[str, Any]:
    return {
        "content": [{"type": "text", "text": json.dumps(data, ensure_ascii=False, separators=(",", ":"))}],
        "structuredContent": data,
        "isError": is_error,
    }


def handle(client: CbrClient, message: dict[str, Any]) -> dict[str, Any] | None:
    method = message.get("method")
    request_id = message.get("id")
    if "id" not in message:
        log(f"notification: {method}")
        return None
    response: dict[str, Any] = {"jsonrpc": "2.0", "id": request_id}
    try:
        if method == "initialize":
            requested_version = (message.get("params") or {}).get("protocolVersion")
            response["result"] = {
                "protocolVersion": requested_version or PROTOCOL_VERSION,
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
                "instructions": "Официальные данные Банка России. Даты инструментов — YYYY-MM-DD. Курсы относятся к рублю и учитывают номинал валюты.",
            }
        elif method == "ping":
            response["result"] = {}
        elif method == "tools/list":
            response["result"] = {"tools": TOOLS}
        elif method == "tools/call":
            params = message.get("params") or {}
            name = params.get("name")
            args = params.get("arguments") or {}
            if not isinstance(name, str) or not isinstance(args, dict):
                raise CbrError("tools/call требует строковое name и объект arguments.")
            try:
                response["result"] = result_payload(execute(client, name, args))
            except CbrError as exc:
                response["result"] = result_payload({"error": str(exc), "tool": name}, True)
        else:
            response["error"] = {"code": -32601, "message": f"Метод не поддерживается: {method}"}
    except Exception as exc:  # Защита основного цикла от непредвиденной ошибки одного запроса.
        log(f"internal error: {exc!r}")
        response["error"] = {"code": -32603, "message": "Внутренняя ошибка CBR MCP."}
    return response


def main() -> int:
    client = CbrClient()
    log(f"{SERVER_NAME} {SERVER_VERSION} started")
    for line in sys.stdin.buffer:
        if not line.strip():
            continue
        try:
            message = json.loads(line)
            if not isinstance(message, dict):
                raise ValueError("JSON-RPC message is not an object")
            response = handle(client, message)
        except (json.JSONDecodeError, ValueError) as exc:
            response = {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": f"Некорректный JSON-RPC: {exc}"}}
        if response is not None:
            output = json.dumps(response, ensure_ascii=False, separators=(",", ":")) + "\n"
            sys.stdout.buffer.write(output.encode("utf-8"))
            sys.stdout.buffer.flush()
    log("stdin closed, stopping")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
