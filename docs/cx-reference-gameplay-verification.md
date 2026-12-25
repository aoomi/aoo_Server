# 扯旋玩法修复与验证

基准：`D:/CocosCreator/ez/dd/NewServer/GameServer/DD_Game/src/ww/chess/cx/`、公共 `RoomHandler.java`，以及 NewClient 的 `ChessCxRoomWindow.ts`、`ChessCxRoomData.ts`。保留当前 `chengdu2999 / poker:cx / cx-v1.0.0`、Session、独立结算引擎、权威快照和 CommonRoom 架构。

## 修复内容

| 项目 | 修复后行为 |
| --- | --- |
| 普通比牌 | 尾大且头不小才赢；尾相同按头比较；头尾互有胜负不互吃普通下注。 |
| 芒池与底皮 | 领取上限包含底皮；最大组领取受限后，按参考尾排序继续分配；同牌按参考整数百分比分配，并处理弃牌者额度。 |
| 特殊结算 | 支持三花退款、单独存活者、无人实际下注的揍芒、头大不输底。 |
| 行动顺序 | 首庄随机；后续庄家向更大的物理座位号轮换并回绕；首轮从庄家下家开始；补牌后以新补散牌最强者先行动，同级按庄家之后的补牌顺序决定。 |
| 芒分开关 | 关闭手手芒后未升芒不收基础芒；关闭休芒仍把当局已收芒分计入池，但不升芒；揍芒赢家下一局免升芒部分。 |
| 连续升芒 | 保留参与历史与每座升芒游标；升芒次数继续累计，仅每级倍率封顶；支持梯番、滚番与后来加入者补齐。 |
| 防火牌 | 首轮仅当前行动者与下一有效座位能看自己的前两张牌；第三、第四张为明牌；关开关时立即可看自己底牌。 |
| 拆牌后的牌面 | 另外保留原始发牌位置，拆牌规范化不会把原来的底牌作为补牌提前显示；原始位置不下发给客户端。旧快照没有原始位置时，已拆手牌在统一亮牌前继续显示牌背。 |
| 站起限制 | 局间按 EVERYONE / LOSER_ONLY / NOBODY 校验；输可站起比较当前累计积分与带入积分，打平也允许；客户端使用服务端 canStand，避免提交被规则禁止的站起。 |

站起继续使用当前工程的等待、局间、终局生命周期；未引入旧服“对局中申请、结算后执行”的延期站起队列。当前 8 人上限、收费方式、拆牌延时费用和其他未请求的功能保持原有范围。

## 参考实现的记账特例

为了按用户指定的 NewServer 实现对齐，保留其两个实际结算行为，并显式记账：

- `baseRefund` / `lastBaseRefund`：头大不输底的额外底皮返还。
- `unallocatedDroppedStake` / `lastUnallocatedDroppedStake`：按参考赢家额度分配后，弃牌者未分配出去、也不退款的余额。

结果校验为：`玩家积分变动之和 + 芒池变化 = 底皮额外返还 - 弃牌未分配余额`。没有这两个特例时仍严格守恒。没有把这些差额暗中摊给其他玩家。

快照版本升级为 11，记录防火牌、原始拆牌位置、免升芒座位及上述记账字段；旧字段缺失时使用兼容默认值。协议消息名和玩法版本不变。

## 自动化验证

最终针对性服务端运行：**39 项测试通过，0 失败、0 错误**。

- `CxReferenceGameplayTest`：22 项；包含 1,500 组多人结算与 180 组单存活、三花等分支对比，共 **1,680 组**独立参考对照。
- `CxSettlementEngineTest`：8 项。
- `CxHandEvaluatorTest`：8 项。
- `CxRandomSeatTest#legacySnapshotUpgradeIsDeterministicAndContinuesFromOccupiedCount`：1 项；更新快照版本断言，并排除本用例不关注的实时时钟留座时间差。

`NewServerSettlementOracle.java` 冻结了参考 `CXRoom.settelment` 方法，去掉注释但不改变方法控制流，仅以测试适配器替代房间、玩家等外围接口。参考原文件 SHA-256 为：

`41b1dd68187bdf18977336f2f40b1f6fe49827e2ded4e16a3a7aa8894c537d17`

适配时将当前整数单位映射到参考最小分单位；生产代码仍使用整数与 long，不引入旧服 double 分数模型。

服务端命令（在 aoo_Server 下，JDK 25）：

```powershell
.\mvnw.cmd -pl modules/gameplay/games/poker/cx -am `
  -Dexec.skip=true -Daoo.unused02.bootstrap.skip=true `
  '-Dtest=CxReferenceGameplayTest,CxSettlementEngineTest,CxHandEvaluatorTest,CxRandomSeatTest#legacySnapshotUpgradeIsDeterministicAndContinuesFromOccupiedCount' `
  -Dsurefire.failIfNoSpecifiedTests=false test
```

本地实际通过的运行使用缓存 Maven 3.9.16 可执行文件。普通 Maven 入口先遇到已有品牌边界扫描失败及缺少 Ruby；上面两个参数仅在本次验证运行跳过这些外围脚本，没有改动 pom 或检查配置。因此本报告不声称工程完整门禁通过。

客户端：

- 新增站起策略测试 3 项通过。
- 连同现有 CX 结算重入和共享座位积分投影，筛选运行共 **6 项通过、9 项非 CX 用例跳过、0 失败**。
- TypeScript **4.9.5** 全工程 `--noEmit` 检查通过。

```powershell
# AOO_TEST_TYPESCRIPT 指向本机 TypeScript 4.9.5 包。
node --test --test-name-pattern='^CX|NN, CX' `
  tests/games/cd299/reference-stand-policy.test.mjs `
  tests/games/settlement-reentry-nn-zjh-cx.test.mjs
# AOO_COCOS_TSC 指向同版编译器的 lib/tsc.js。
node scripts/verify-client-manager.mjs --typecheck
```

## 扩大回归的原有失败

没有将扩大回归失败写成“全部通过”：

- 原有服务端测试中，排除新增参考测试及已修正预期的结算引擎测试，92 项在修改前已有 **47 项失败**。用 Git HEAD 的原 Session、结算引擎和牌型计算器单独编译复跑，确认这些失败已存在，主要包含旧测试“坐下即开局”的前提与当前手动准备生命周期不符。
- 修复后同组仍有这 47 项原有失败，没有新增失败测试名。快照升级用例的版本断言随版本 11 更新。
- 客户端混合 NN/ZJH/CX 测试完整运行有 5 项失败；以 Git HEAD 源码隔离复跑也有相同 5 项失败，如缺失 `nnUsesFloatingSettlement` 测试绑定。CX 筛选用例通过。

本次没有启动 Cocos 实机、联机房间或部署服务；验证结论限于实际编译、自动化玩法测试、独立参考数值对照、快照恢复和客户端类型检查。

运行日志位于工作区 `.codex-tmp/cx-targeted.log`、`cx-client-targeted.log`、`cx-client-typecheck.log`；修改前后服务端比较输出在 `.codex-tmp/cx-server-baseline/`，客户端原始基线输出在 `.codex-tmp/cx-client-baseline.log`。

## 三种结算方式重构后的本地验证

- 开启成都扯旋 2999，入口使用 poker-cx。区域组 1、3、26 分别提供全桌局数、个人分钟数和个人局数。默认全桌 10 局。所有人旁观入房，随机占座后 30 秒内确认带入，补分留座 120 秒。
- 个人周期按实际发牌名单计数。全桌到期结算时按贡献分配剩余芒池，个人到期保留桌面芒池。新增表 aoo_cx_player_settlement 与权威快照同事务写入。发布前需应用 V20261226_01 并核对 2999 的 XML 发布标识与运行清单。7999 进入配置摘要，扯旋不查询数据库价格和定价登记表。建房和占座不收费，确认带入和补分按每笔带入向上取整，由大厅房主或俱乐部、联盟对应付款方支付。实际参与时确认扣款，未参与就释放座位按原单退款。可在 7999 同时设置 freeStart 和 freeEnd 两个 ISO 8601 时间，freePeriodExempt=1 时从开始时刻起到结束时刻前免收。未配置时间范围时正常计费。
- 离线 Maven 通过 48 项扯旋测试及 1 项公共结算测试。CxCycleTest 包括连续 100 手、补分、断线恢复、站起、个人到期和全桌退款。缓存编译的 CxXmlRulesTest、CxCyclePersistenceTest 共 6 项通过，覆盖真实 XML、H2 回滚与重复写入。
- 本地完整 Maven 缺少 JUnit 聚合依赖。选取 60 项跨游戏与基础设施用例离线比较，基线失败 47 项，修改后 46 项，未发现新增失败用例名。以上记录不代表全量回归通过。
