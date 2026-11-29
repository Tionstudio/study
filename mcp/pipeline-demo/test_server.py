#!/usr/bin/env python3
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from server import PipelineDemo, handle


class PipelineDemoTests(unittest.TestCase):
    def setUp(self):
        self.temp_dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp_dir.cleanup)
        root = Path(self.temp_dir.name)
        self.audit_path = root / "calls.jsonl"
        self.env = patch.dict(os.environ, {"PIPELINE_DEMO_OUTPUT_DIR": str(root / "output"), "PIPELINE_DEMO_LOG": str(self.audit_path)})
        self.env.start()
        self.addCleanup(self.env.stop)
        self.service = PipelineDemo()
        self.next_id = 0

    def call(self, name, arguments):
        self.next_id += 1
        response = handle(self.service, {"jsonrpc": "2.0", "id": self.next_id, "method": "tools/call", "params": {"name": name, "arguments": arguments}})
        self.assertNotIn("error", response)
        return response["result"]

    def run_pipeline(self, search_scenario, summarize_scenario="success"):
        calls = []
        search = self.call("search", {"query": "курсы валют", "scenario": search_scenario})
        calls.append("search")
        self.assertFalse(search["isError"])
        data = search["structuredContent"]
        if not data["items"]:
            return calls, search, None, None
        summary = self.call("summarize", {"searchId": data["searchId"], "items": data["items"], "scenario": summarize_scenario})
        calls.append("summarize")
        if summary["isError"]:
            return calls, search, summary, None
        summary_data = summary["structuredContent"]
        saved = self.call("saveToFile", {**summary_data, "fileName": "pipeline-success.txt"})
        calls.append("saveToFile")
        return calls, search, summary, saved

    def test_protocol_and_exact_tool_list(self):
        initialized = handle(self.service, {"jsonrpc": "2.0", "id": 100, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}})
        self.assertEqual("pipeline-demo", initialized["result"]["serverInfo"]["name"])
        tools = handle(self.service, {"jsonrpc": "2.0", "id": 101, "method": "tools/list", "params": {}})
        self.assertEqual({"search", "summarize", "saveToFile"}, {tool["name"] for tool in tools["result"]["tools"]})
        self.assertEqual(3, len(tools["result"]["tools"]))
        self.assertIsNone(handle(self.service, {"jsonrpc": "2.0", "method": "notifications/initialized", "params": {}}))

    def test_success_preserves_all_data_between_tools(self):
        calls, search, summary, saved = self.run_pipeline("success")
        self.assertEqual(["search", "summarize", "saveToFile"], calls)
        search_data = search["structuredContent"]
        summary_data = summary["structuredContent"]
        self.assertEqual(2, summary_data["sourceCount"])
        self.assertEqual(search_data["searchId"], summary_data["sourceSearchId"])
        self.assertIn("USD: 82.27 RUB", summary_data["text"])
        self.assertIn("EUR: 95.41 RUB", summary_data["text"])
        self.assertFalse(saved["isError"])
        saved_data = saved["structuredContent"]
        self.assertEqual(summary_data["summaryId"], saved_data["summaryId"])
        output = Path(saved_data["path"])
        self.assertEqual(summary_data["text"] + "\n", output.read_text(encoding="utf-8"))
        audit = [json.loads(line) for line in self.audit_path.read_text(encoding="utf-8").splitlines()]
        self.assertEqual(search_data["items"], audit[1]["arguments"]["items"])
        self.assertEqual(search_data["searchId"], audit[1]["arguments"]["searchId"])
        self.assertEqual(summary_data["text"], audit[2]["arguments"]["text"])
        self.assertEqual(search_data["searchId"], audit[2]["arguments"]["sourceSearchId"])
        self.assertEqual(2, audit[2]["arguments"]["sourceCount"])

    def test_summarize_error_stops_pipeline_without_file(self):
        calls, search, summary, saved = self.run_pipeline("success", "error")
        self.assertEqual(["search", "summarize"], calls)
        self.assertTrue(summary["isError"])
        self.assertIn("Синтетический сбой", summary["structuredContent"]["error"])
        self.assertIsNone(saved)
        self.assertEqual([], list(Path(os.environ["PIPELINE_DEMO_OUTPUT_DIR"]).glob("*.txt")))
        audit = [json.loads(line) for line in self.audit_path.read_text(encoding="utf-8").splitlines()]
        self.assertEqual(["search", "summarize"], [entry["tool"] for entry in audit])
        self.assertTrue(audit[-1]["isError"])

    def test_empty_search_is_success_and_stops_pipeline(self):
        calls, search, summary, saved = self.run_pipeline("empty")
        self.assertEqual(["search"], calls)
        self.assertFalse(search["isError"])
        self.assertEqual([], search["structuredContent"]["items"])
        self.assertEqual(0, search["structuredContent"]["count"])
        self.assertIsNone(summary)
        self.assertIsNone(saved)
        self.assertEqual(1, len(self.audit_path.read_text(encoding="utf-8").splitlines()))

    def test_empty_items_and_empty_summary_are_rejected(self):
        empty_summary = self.call("summarize", {"searchId": "search-test", "items": [], "scenario": "success"})
        self.assertTrue(empty_summary["isError"])
        self.assertIn("непустым массивом", empty_summary["structuredContent"]["error"])
        empty_save = self.call("saveToFile", {"summaryId": "summary-test", "sourceSearchId": "search-test", "sourceCount": 1, "text": " ", "fileName": "invalid.txt"})
        self.assertTrue(empty_save["isError"])
        self.assertIn("непустой строкой", empty_save["structuredContent"]["error"])

    def test_save_rejects_path_traversal(self):
        result = self.call("saveToFile", {"summaryId": "summary-test", "sourceSearchId": "search-test", "sourceCount": 1, "text": "Сводка", "fileName": "../outside.txt"})
        self.assertTrue(result["isError"])

    def test_real_stdio_handshake_and_call(self):
        process = subprocess.Popen([sys.executable, str(Path(__file__).with_name("server.py"))], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, encoding="utf-8")
        self.addCleanup(process.kill)
        requests = [
            {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
            {"jsonrpc": "2.0", "method": "notifications/initialized", "params": {}},
            {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "search", "arguments": {"query": "smoke", "scenario": "empty"}}},
        ]
        for request in requests:
            process.stdin.write(json.dumps(request, ensure_ascii=False) + "\n")
            process.stdin.flush()
        initialized = json.loads(process.stdout.readline())
        called = json.loads(process.stdout.readline())
        self.assertEqual("pipeline-demo", initialized["result"]["serverInfo"]["name"])
        self.assertEqual([], called["result"]["structuredContent"]["items"])
        process.stdin.close()
        self.assertEqual(0, process.wait(timeout=5))
        process.stdout.close()
        process.stderr.close()


if __name__ == "__main__":
    unittest.main(verbosity=2)
