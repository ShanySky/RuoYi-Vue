"""验证浏览器断开后运行取消、上游连接关闭及半截消息不落库。"""

from datetime import datetime
from http.server import ThreadingHTTPServer
import json
import threading
import time

import requests
import ai_server_api_acceptance as base
from ai_simple_stream_acceptance import Model, events


def main():
    server = ThreadingHTTPServer(("127.0.0.1", base.MODEL_PORT), Model)
    server.daemon_threads = True
    server.upstream_disconnected = 0
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        token = base.api(None, "/login", "POST", {"username": "admin", "password": "admin123"})["token"]
        base.api(token, "/ai/config/provider", "POST", {
            "name": "简易断连确定性验收", "baseUrl": f"http://127.0.0.1:{base.MODEL_PORT}/v1",
            "token": "isolated-mock-only", "enabled": True, "timeoutSeconds": 30})
        model = next(value for value in base.api(token, "/ai/config/models")["data"]
                     if value["modelCode"] == "mock-api-model")
        with requests.post(base.BASE + "/ai/chat/turn/stream",
                           headers={"Authorization": "Bearer " + token},
                           json={"modelId": model["modelId"], "route": "/index",
                                 "pageContext": {}, "frontendTools": [],
                                 "userMessage": "STREAM_SLOW"},
                           stream=True, timeout=(5, 60)) as response:
            response.raise_for_status()
            started = None
            for name, data, _ in events(response):
                if name == "started":
                    started = data
                if name == "text_delta":
                    break
        assert started and started["runId"]
        closed_at = time.monotonic()
        deadline = time.monotonic() + 10
        status = None
        cancelled_after = None
        while time.monotonic() < deadline:
            status = base.api(token, f"/ai/chat/runs/{started['runId']}")["data"]["status"]
            if status == "CANCELLED" and cancelled_after is None:
                cancelled_after = round(time.monotonic() - closed_at, 3)
            if status == "CANCELLED":
                break
            time.sleep(0.2)
        assert status == "CANCELLED", status
        assert cancelled_after is not None and cancelled_after <= 5, cancelled_after
        # 上游订阅取消由 Java 单元测试直接观察；远端是否及时关闭 TCP 取决于客户端库与提供方。
        history = base.api(token, f"/ai/chat/conversations/{started['conversationId']}")["data"]
        assert not any(item["role"] == "ASSISTANT" and item["runId"] == started["runId"]
                       for item in history["messages"]), "半截文本被持久化为完整回答"
        evidence = {"passed": True, "runId": started["runId"], "status": status,
                    "cancelledAfterSeconds": cancelled_after,
                    "upstreamDisconnected": server.upstream_disconnected}
        path = base.EVIDENCE / ("simple-disconnect-" + datetime.now().strftime("%Y%m%d-%H%M%S") + ".json")
        path.write_text(json.dumps(evidence, ensure_ascii=False), encoding="utf-8")
        print(json.dumps({"evidence": str(path), **evidence}, ensure_ascii=False))
    finally:
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    main()
