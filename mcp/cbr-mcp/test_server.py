#!/usr/bin/env python3
import unittest
from decimal import Decimal

from server import CbrClient, CbrError, execute, handle

DAILY = b'''<?xml version="1.0" encoding="windows-1251"?>
<ValCurs Date="28.11.2026" name="Foreign Currency Market">
  <Valute ID="R01235"><NumCode>840</NumCode><CharCode>USD</CharCode><Nominal>1</Nominal><Name>US Dollar</Name><Value>90,0000</Value><VunitRate>90,0000</VunitRate></Valute>
  <Valute ID="R01239"><NumCode>978</NumCode><CharCode>EUR</CharCode><Nominal>1</Nominal><Name>Euro</Name><Value>81,0000</Value><VunitRate>81,0000</VunitRate></Valute>
  <Valute ID="R01375"><NumCode>156</NumCode><CharCode>CNY</CharCode><Nominal>10</Nominal><Name>Yuan</Name><Value>120,0000</Value><VunitRate>12,0000</VunitRate></Valute>
</ValCurs>'''
KEY_RATE = b'''<?xml version="1.0" encoding="utf-8"?>
<soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/"><soap:Body><KeyRateResponse xmlns="http://web.cbr.ru/"><KeyRateResult><diffgr:diffgram xmlns:diffgr="urn:schemas-microsoft-com:xml-diffgram-v1"><KeyRate><KR><DT>2026-11-01T00:00:00</DT><Rate>16.50</Rate></KR><KR><DT>2026-11-15T00:00:00</DT><Rate>16.00</Rate></KR></KeyRate></diffgr:diffgram></KeyRateResult></KeyRateResponse></soap:Body></soap:Envelope>'''


def fake_fetch(url, body, headers):
    return KEY_RATE if body is not None else DAILY


class CbrTests(unittest.TestCase):
    def setUp(self):
        self.client = CbrClient(fake_fetch)

    def test_rates_include_nominal_and_unit_rate(self):
        result = execute(self.client, "get_currency_rate", {"currency": "cny", "date": "2026-11-28"})
        self.assertEqual("28.11.2026", result["date"])
        self.assertEqual(10, result["currency"]["nominal"])
        self.assertEqual("12", result["currency"]["unitRate"])

    def test_conversion_uses_cbr_rates(self):
        result = execute(self.client, "convert_currency", {"amount": "90", "from": "USD", "to": "EUR", "date": "2026-11-28"})
        self.assertEqual("100", result["result"])

    def test_key_rate_is_sorted(self):
        result = execute(self.client, "get_key_rate", {"from": "2026-11-01", "to": "2026-11-28"})
        self.assertEqual(2, result["count"])
        self.assertEqual("16.5", result["points"][0]["rate"])

    def test_invalid_date_is_tool_error(self):
        response = handle(self.client, {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "get_exchange_rates", "arguments": {"date": "tomorrow"}}})
        self.assertTrue(response["result"]["isError"])
        self.assertIn("YYYY-MM-DD", response["result"]["structuredContent"]["error"])

    def test_protocol_and_tool_list(self):
        initialized = handle(self.client, {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}})
        self.assertEqual("cbr-mcp", initialized["result"]["serverInfo"]["name"])
        tools = handle(self.client, {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}})
        self.assertEqual(4, len(tools["result"]["tools"]))
        self.assertIsNone(handle(self.client, {"jsonrpc": "2.0", "method": "notifications/initialized", "params": {}}))


if __name__ == "__main__":
    unittest.main(verbosity=2)
