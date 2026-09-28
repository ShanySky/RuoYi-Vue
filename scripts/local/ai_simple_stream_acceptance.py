"""任务专用确定性模型：验证真实增量、断连取消和三十二轮服务端工具。"""

from datetime import datetime
from http.server import ThreadingHTTPServer
import json
import socket
import time

import requests
import ai_server_api_acceptance as base


def long_tools(_body, messages, _latest, _name):
    completed = sum(message.get("role") == "tool" for message in messages)
    if completed < 32:
        return base.tool("server_api_search", {"query": "岗位"})
    return {"role": "assistant", "content": "LONG_TOOLS_DONE"}


base.SCENARIOS.update({
    "STREAM_TEST": lambda *_: {"role": "assistant", "content": "你好，流式输出完成"},
    "STREAM_SLOW": lambda *_: {"role": "assistant", "content": "开始，等待结束"},
    "LONG_TOOLS": long_tools,
})


class Model(base.Model):
    def send(self, body):
        if not getattr(self, "streaming", False) or "choices" not in body:
            return super().send(body)
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        choice = body["choices"][0]
        message = choice["message"]

        def frame(value):
            self.wfile.write(("data: " + json.dumps({
                "id": body["id"], "model": body["model"], **value
            }, ensure_ascii=False) + "\n\n").encode("utf-8"))
            self.wfile.flush()

        try:
            if "tool_calls" in message:
                calls = [{**call, "index": index} for index, call in enumerate(message["tool_calls"])]
                frame({"choices": [{"index": 0, "delta": {
                    "role": "assistant", "tool_calls": calls}, "finish_reason": None}]})
            else:
                content = message.get("content") or ""
                middle = max(1, len(content) // 2)
                frame({"choices": [{"index": 0, "delta": {
                    "role": "assistant", "content": content[:middle]}, "finish_reason": None}]})
                if content == "开始，等待结束":
                    deadline = time.monotonic() + 8
                    while time.monotonic() < deadline:
                        try:
                            self.connection.settimeout(0.2)
                            if not self.connection.recv(1, socket.MSG_PEEK):
                                self.server.upstream_disconnected += 1
                                return
                        except socket.timeout:
                            pass
                        except OSError:
                            self.server.upstream_disconnected += 1
                            return
                else:
                    time.sleep(0.75 if content == "你好，流式输出完成" else 0.25)
                frame({"choices": [{"index": 0, "delta": {
                    "content": content[middle:]}, "finish_reason": None}]})
            frame({"choices": [{"index": 0, "delta": {},
                               "finish_reason": choice["finish_reason"]}]})
            frame({"choices": [], "usage": body["usage"]})
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            self.server.upstream_disconnected += 1


def events(response):
    name = None
    content = []
    for raw in response.iter_lines(chunk_size=1):
        line = raw.decode("utf-8")
        if line.startswith("event:"):
            name = line[6:].strip()
        elif line.startswith("data:"):
            content.append(line[5:].strip())
        elif not line and content:
            yield name, json.loads("\n".join(content)), time.monotonic()
            name, content = None, []


def main():
    server = ThreadingHTTPServer(("127.0.0.1", base.MODEL_PORT), Model)
    server.daemon_threads = True
    server.upstream_disconnected = 0
    import threading
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        token = base.api(None, "/login", "POST", {"username": "admin", "password": "admin123"})["token"]
        base.api(token, "/ai/config/provider", "POST", {
            "name": "简易流式确定性验收", "baseUrl": f"http://127.0.0.1:{base.MODEL_PORT}/v1",
            "token": "isolated-mock-only", "enabled": True, "timeoutSeconds": 30})
        models = base.api(token, "/ai/config/models")["data"]
        model = next(value for value in models if value["modelCode"] == "mock-api-model")
        headers = {"Authorization": "Bearer " + token}
        common = {"modelId": model["modelId"], "route": "/index",
                  "pageContext": {}, "frontendTools": []}
        url = base.BASE + "/ai/chat/turn/stream"

        with requests.post(url, headers=headers, json={**common, "userMessage": "STREAM_TEST"},
                           stream=True, timeout=(5, 60)) as response:
            response.raise_for_status()
            received = list(events(response))
        names = [event[0] for event in received]
        assert names == ["started", "text_delta", "text_delta", "completed"], names
        assert "".join(event[1]["text"] for event in received if event[0] == "text_delta") == "你好，流式输出完成"
        assert received[-1][1]["message"] == "你好，流式输出完成"
        assert received[-1][2] - received[1][2] >= 0.20, "文本只在完整响应后模拟分段"

        with requests.post(url, headers=headers, json={**common, "userMessage": "LONG_TOOLS"},
                           stream=True, timeout=(5, 180)) as response:
            response.raise_for_status()
            chain = list(events(response))
        assert chain[-1][0] == "completed" and chain[-1][1]["message"] == "LONG_TOOLS_DONE", chain[-1]
        long_run = chain[0][1]["runId"]
        history = base.api(token, f"/ai/chat/conversations/{chain[0][1]['conversationId']}")["data"]
        tool_results = [item for item in history["messages"] if item["role"] == "TOOL"
                        and item["runId"] == long_run]
        assert len(tool_results) == 32, len(tool_results)

        with requests.post(url, headers=headers, json={**common, "userMessage": "STREAM_SLOW"},
                           stream=True, timeout=(5, 60)) as response:
            response.raise_for_status()
            started = None
            for name, data, _ in events(response):
                if name == "started":
                    started = data
                if name == "text_delta":
                    break
        assert started and started["runId"]
        deadline = time.monotonic() + 5
        status = None
        while time.monotonic() < deadline:
            status = base.api(token, f"/ai/chat/runs/{started['runId']}")["data"]["status"]
            if status == "CANCELLED":
                break
            time.sleep(0.2)
        assert status == "CANCELLED", status
        state = base.api(token, f"/ai/chat/conversations/{started['conversationId']}")["data"]
        assert not any(item["role"] == "ASSISTANT" and item["runId"] == started["runId"]
                       for item in state["messages"]), "半截输出不应保存为完整回答"

        evidence = {"passed": True, "streamEvents": names, "firstDeltaBeforeCompletionSeconds":
                    round(received[-1][2] - received[1][2], 3), "longToolResults": len(tool_results),
                    "longRunId": long_run, "cancelledRunId": started["runId"], "cancelStatus": status,
                    "upstreamDisconnected": server.upstream_disconnected}
        path = base.EVIDENCE / ("simple-stream-" + datetime.now().strftime("%Y%m%d-%H%M%S") + ".json")
        path.write_text(json.dumps(evidence, ensure_ascii=False), encoding="utf-8")
        print(json.dumps({"evidence": str(path), **evidence}, ensure_ascii=False))
    finally:
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    main()
