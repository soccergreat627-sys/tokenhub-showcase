[返回首页](../README.md)　/　[运行手册](RUNBOOK.md)

# API 使用指南

下列示例使用本机展示版。外部调用使用用户 API Key，管理控制台使用密码登录得到的会话。首次演示生成的用户密钥保存在 `deploy/runtime/member.key`，属于本机私密文件。下面的 Python 示例没有第三方依赖。

## 账号与调用凭据

- 用户在「API Key 管理」中自助创建和停用密钥，或由管理员从「用户与额度」代为签发。每人最多 20 把有效密钥。只有签发时显示完整密钥，列表仅提供掩码。请为不同应用分别签发。
- 网页使用登录会话，按所选密钥的编号提交调用。服务端重新核对密钥所属用户、状态、有效期和防重要求。管理员会话不能访问个人调用接口，管理账号不能持有可调用模型的密钥。
- 站内「API 文档」可切换 cURL、Python 和 JavaScript。调用台每次主动发送自动生成 UUID，流式重连只补读原请求。
- 密钥的「外部程序调用防重」选项控制外部程序是否必须传 `Idempotency-Key`。启用后，缺少该请求头的聊天调用返回 400。关闭后仍可主动传入。已成功的请求在同一把 API Key 下重复提交原键会收到 409，不能再次生成。

## 完成一次文本调用

从仓库根目录运行以下代码，或运行 [流式客户端](../scripts/example.py)。

```python
import json
import uuid
from pathlib import Path
from http.client import HTTPConnection

key = Path("deploy/runtime/member.key").read_text("ascii").strip()
headers = {
    "Authorization": "Bearer " + key,
    "Content-Type": "application/json",
    "Idempotency-Key": str(uuid.uuid4()),
}
body = {
    "model": "qwen-flash",
    "messages": [{"role": "user", "content": "Hello TokenHub"}],
    "max_tokens": 32,
    "stream": False,
}
conn = HTTPConnection("127.0.0.1", 28086, timeout=30)
try:
    conn.request("POST", "/v1/chat/completions", json.dumps(body), headers)
    response = conn.getresponse()
    print(response.status, response.getheader("X-Request-Id"))
    print(json.loads(response.read()))
finally:
    conn.close()
```

同一业务请求复用同一个幂等键。若重复提交返回 409，请检查原请求号。不要为同一生成重新分配一个幂等键。不同的业务请求应使用不同的键。

## 接口范围

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/v1/models` | 查询当前可用的模型 |
| POST | `/v1/chat/completions` | 普通文本或 SSE 流式聊天 |
| GET | `/v1/streams/{rid}?after=7` | 从第 8 个完整事件起补读 |
| GET | `/v1/streams/by-ref/{ref}?after=0` | 未拿到响应头时，用原客户端引用找回订单 |
| POST | `/v1/streams/{rid}/stop` | 请求停止，JSON 请求体为 `{}` |
| POST | `/v1/streams/by-ref/{ref}/stop` | 通过客户端引用请求停止 |

回放与停止是 TokenHub 扩展。保留最初请求使用的用户密钥。SDK 访问要核对用户和 API Key 归属。控制台走独立的 `/api/session`、`/api/me` 与 `/api/admin` 路径。

## 游标与断线恢复

1. 首次请求设置 `stream: true`。需要用量时加入 `stream_options: {"include_usage": true}`。额外发送 `X-Stream-Ref`，值为小写 UUID，同时保存响应头中的 `X-Request-Id`。`X-Gateway-Node` 标明本次响应的交付节点，跨节点补读时可能变化。
2. 按 SSE 空行边界组装事件。只有成功解析并处理完整事件后才推进游标。标识符按事件编号，单次 TCP 读取可能只有半个 UTF-8 字符，也可能包含多个事件。
3. 连接异常且未见终态时，向同一节点或另一节点发起 GET，携带最后已处理的事件号。只补读原单。若请求尚未创建或回放过期，检查历史记录再决定是否发起新任务。
4. 正常结束检查 `[DONE]`。观察到错误事件时按事件原因处理。用户点停止后继续接收可能到达的尾段，停止接口的 `accepted` 仅表示网关是否受理。

```text
id: 7
data: {"choices":[{"index":0,"delta":{"content":"示例"}}]}

id: 8
data: [DONE]

```

上面只展示帧结构。完整实现见 [控制台流读取器](../src/main/resources/static/console/streams.js)、[网关回放控制器](../src/main/java/com/tokenhub/stream/ReplayController.java) 和 [跨节点核验脚本](../scripts/stream_resume_test.py)。

## 处理失败

| 信号 | 建议 |
| --- | --- |
| 400 | 检查消息是否为文本、参数是否受支持。协议范围以 [ChatController](../src/main/java/com/tokenhub/controller/ChatController.java) 校验为准。 |
| 401 / 403 | 核对密钥、账号状态和资源归属。 |
| 402 | 可用额度不足，查看余额与预留。 |
| 409 | 处理重复幂等键、状态冲突或游标越界，先检查原请求。 |
| 429 / 503 | 检查限额、在途请求和可用路由。避免无界重试。 |
| 502 / 504 | 核查渠道故障与超时。已发送的上游调用可能已经产生费用。 |

HTTP 200 只代表流已建立，完整结果还要结合结束事件、调用记录和计费来源判断。
