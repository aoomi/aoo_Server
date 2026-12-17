# 红包练习服务（本机合成验收）
此模块只计算和记录本次练习的红包份额。数值单位是**练习金币**，不是大厅金币，不可兑换或转移；命中雷号只是展示结果，分片金额不变，不扣玩家或发包人的任何资产。不连接钱包、支付、数据库，也没有对外入口。

## 边界
- 未接入 Gateway 或 Bootstrap；默认不对客户端开启。离线小游戏在未接入前不请求本模块。HTTP 适配层默认不注册，显式测试启用仍须绑定回环并用宿主提供的授权身份。
- 练习账号内部 ID 只来自授权器。请求体禁止覆盖它，也不能指定昵称或头像。响应不返回内部 ID，使用合成昵称／内置练习头像；查看自己发的红包时显示「我」。真实资料不作为练习展示数据。
- 分享记录保留在当次实例内，重开测试服务会清空。锁保护发包重试和领取。只承诺单进程练习并发语义，不承诺多机持久化。达到 1000 封上限后不再新建。

## 本机请求
路径前缀：`/api/v2/practice/red-envelopes`。请求使用宿主认可的帐号或测试授权头；隔离测试使用合成授权，未部署任何公开接口。成功信封为 `{"code":"OK","data":...}`，失败为 `{"code":"错误编号","message":"中文提示"}`。

| 方法与后缀 | 参数／响应 |
| --- | --- |
| GET /config | `{stages,presets,shareCount,minePositions}`；预设有 `id,stageId,coinAmount` |
| GET /packs | 可选 `stageId,limit`；`{packs:[Pack]}` |
| POST /packs | `Idempotency-Key` 与 JSON `{"presetId":"joy-1000","shareCount":5,"mineDigit":7,"minePosition":2}`；返回 Pack |
| GET /packs/{id} | Pack |
| POST /packs/{id}/claim | JSON `{}` 即可；`{pack,claim:{coinAmount,mineHit}}` |
| GET /history | 可选 `limit`；只查自己的 `{claims:[{packId,coinAmount,mineHit,claimedAt}]}` |

Pack 字段：`id,presetId,stageId,coinAmount,shareCount,remainingShares,mineDigit,minePosition,status,createdAt,senderNickname,senderAvatarKey,claimedByMe`。状态 `OPEN`／`EXHAUSTED`；头像键 `practice-amber`／`practice-blue`／`practice-jade`。

预设：休闲 `casual` 100/200/300，欢乐 `joy` 680/1000/1200，进阶 `advanced` 2000/3000/5000。份数 3–10（默认 5，如果省略份数）；雷号 0–9，位置从**右边**数 1–3，分片没有该位时不是 0、不能踩雷。每份正数，所有分片合计等于预设。允许发包人在相同「一人一次」规则下领取。

同授权身份以同一幂等键重复创建相同内容返回原包（含当时最新剩余份数）。换参数是 409 `IDEMPOTENCY_CONFLICT`。重复领返回 409 `ALREADY_CLAIMED`、没领过但已空是 409 `PACK_EXHAUSTED`；状态和历史可用来核对上一次结果，不重放扣款或奖励。

## 复验
从 Server 目录运行：
```sh
./mvnw -o -f modules/social-ops/RedEnvelope/pom.xml clean test
```
测试会自动启动并停止临时回环 HTTP（随机端口），没有常驻进程；使用固定合成种子验证结果和并发。真正挂网关/登录绑定、钱包集成与发布不属于本次工作。

### 可选：手工调用短时演示
只有明确运行下列测试命令才启一个回环临时端口，60 秒后自动停止。首次按日志抄入随机 URL 和临时合成令牌；它们不是服务器或用户账号凭证。演示命令只加载测试类路径，不会启动 Gateway，也不会被打入实际运行包。

```sh
./mvnw -o -f modules/social-ops/RedEnvelope/pom.xml test-compile org.codehaus.mojo:exec-maven-plugin:3.6.3:java -Dexec.mainClass=com.aoo.bcg.redenvelope.RedEnvelopePracticeDemo -Dexec.classpathScope=test '-Dexec.args=--local-practice 60'
```

在第二个终端，将日志中不带引号的两个值分别设为 `PRACTICE_URL`、`PRACTICE_AMBER_TOKEN`，再运行：

```sh
curl -fsS -H "Authorization: Bearer $PRACTICE_AMBER_TOKEN" "$PRACTICE_URL/config"
curl -fsS -H "Authorization: Bearer $PRACTICE_AMBER_TOKEN" "$PRACTICE_URL/packs?stageId=joy"
curl -fsS -H "Authorization: Bearer $PRACTICE_AMBER_TOKEN" -H 'Content-Type: application/json' -d '{}' "$PRACTICE_URL/packs/practice-re-3/claim"
```
