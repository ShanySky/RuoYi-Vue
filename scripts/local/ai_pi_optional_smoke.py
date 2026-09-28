"""显式 Pi、工作空间关闭时的普通聊天冒烟；只在任务专用库运行。"""

from datetime import datetime
import json

import ai_server_api_acceptance as h


def main():
    token = h.api(None, "/login", "POST", {"username": "admin", "password": "admin123"})["token"]
    h.api(token, "/ai/config/provider", "POST", {
        "name": "可选 Pi 确定性验收",
        "baseUrl": f"http://127.0.0.1:{h.MODEL_PORT}/v1",
        "token": "isolated-mock-only",
        "enabled": True,
        "timeoutSeconds": 60,
    })
    model = next(value for value in h.api(token, "/ai/config/models")["data"]
                 if value["modelCode"] == "mock-api-model")
    response = h.api(token, "/ai/chat/turn", "POST", {
        "modelId": model["modelId"], "route": "/index",
        "pageContext": {}, "frontendTools": [],
        "userMessage": "PI_OPTIONAL_SMOKE",
    })["data"]
    assert response["type"] == "MESSAGE" and response["message"] == "AI_OK", response
    evidence = {"passed": True, "runtime": "pi", "workspaceEnabled": False,
                "conversationId": response["conversationId"], "runId": response["runId"]}
    path = h.EVIDENCE / ("pi-optional-smoke-" + datetime.now().strftime("%Y%m%d-%H%M%S") + ".json")
    path.write_text(json.dumps(evidence, ensure_ascii=False), encoding="utf-8")
    print(json.dumps({"evidence": str(path), **evidence}, ensure_ascii=False))


if __name__ == "__main__":
    main()
