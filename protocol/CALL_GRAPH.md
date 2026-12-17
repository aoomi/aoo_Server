# V2 唯一调用图

```text
HTTPS /api/v1 -> HttpRoutePolicy -> 统一鉴权/HttpResult -> ProtocolRegistry -> service
WSS handshake -> SecureWsTicketService(30s/origin/device/once) -> ConnectionSession
WSS frame -> GatewayFrameCodec -> WebSocketRequestGuard -> RoomOwnershipRegistry
          -> RoomOrderedExecutor -> GameWebSocketRouter -> Game SPI -> stable response/push
```

业务入口只能使用机器源中的 `msgId`。`*.dispatch` 是登记过的迁移桥，禁止新增 action；旧数字消息号、动态事件名、直接 transport 调用不属于新调用图。客户端只按 `code` 分支，`message` 仅用于展示。房间写请求在解析后必须通过 routeVersion、protocolVersion 与 fencingToken，再进入单房间有序执行器。

连接、迁移和节点异常返回 `ROUTE_NOT_FOUND`、`ROUTE_MOVED`、`ROUTE_STALE`、`NODE_DRAINING`、`VERSION_INCOMPATIBLE` 或 `FENCING_REJECTED`，并携带 expectedVersion、redirectNode 与 retryAfter；不得根据错误文本推断行为。

## 本房本人携带积分

`GET /api/v2/hall/own-carried-score/{roomId}` 只读鉴权账号的本房当前携带积分；不接收账号、俱乐部、联盟参数。
Hall 同时校验有效座位、当前圈成员和该桌实际联盟范围，只投影本人的 carryCent（保险箱页「携带积分」同源，不包含保险箱）。
返回 roomId/clubId/unionId 与精确十进制字符串。明确当前俱乐部成员且整个 .memberExtras 账号节点尚未创建时，沿用保险箱权威初始值 0；已有节点但值不完整、损坏或不适用时隐藏。真实 0 返回 `"0"`。
不写入、不缓存、不广播、不进入回放。
