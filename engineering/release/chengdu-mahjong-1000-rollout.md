# 成都麻将 1000 发版检查（候选，不能直接激活）

目前正式入口仍为 `1001 / chengdu1001 / chengdu1001-v1.0.0`。候选新房
`1000 / mahjong1000 / mahjong1000-v1.0.0`，数据库 provider 键
`catalog.mahjong1000`；继续复用 `native-mahjong-family`、`mahjong:xue-zhan`、
`CN-51-01`、`chengdu1001` 客户端适配键和现用消息
`mahjong.chengdu1001.dispatch`。信封及房间数据仍携带该房自身的准确版本。
总表条目 sid/key=10001，地区表1000、房卡表6000、总规则表5100及公共表5000不改。
人数×100+局数的报价、付款人规则、同范围授权和旧房勾选结果原样保留。

## 激活前硬条件

1. 在批准的库上用**只读**账号核对 1000 无 game catalog、发布、配置索引、房卡 registry，
   核对候选 code/provider/版本将来不会碰已有身份。不得仅凭仓库判为无占用。
   旧成都快照按 `1001 + chengdu1001 + chengdu1001-v1.0.0` 及锁定的 region/release/generation/hash 查证，
   绝不把 1001 裸号作为成都身份；简阳 Excel/XML 中的 1001 地区编号不受此迁移变更。
2. 用真实地区表及6000计价表生成候选编译配置。内容散列应通过编译重新得到；
   `gameId`、`gameCode`、`playVersion` 均进入规则源散列。不得复制旧 releaseId、
   indexGeneration、内容散列，或手写已签标志。等发行人分配、签发并生成服务器
   current 32 catalog/identity TSV、运行元数据及客户端绑定；正式启动只能消费验证过的发行输入。
   候选映射只可在隔离环境用独立目录 `HALL_XML_MAPPING` 编译；正式默认映射当前不得被覆盖。
3. 当前签发清单限制 32 个 current 身份，1000 取代 1001，而非作为第 33 项。
   必须先接好旧 1001 **已有房**的正式历史证明/提供者隔离通道：由持久的 room_id 读取严格匹配的锁，
   验证旧授权发布、所属参与人以及房间实例/租约/栅栏；返回旧 provider，不进 current
   开房索引，不用请求里给的 ID 驱动。历史证明是与新清单独立的正式发版工件，不能从
   SQLite/H2、测试描述符、任意 XML、首选项或局部代码猜。倒回新建指针时同样保留已经创建的
   1000 房的完整证明及运行能力。当前代码未将这种历史提供者附加到生产路由。 因此即使外层提交了含1000的新清单，启动初验仍显式拒绝开放。
   2026-12-16 开发阶段调整：旧成都专属离线恢复入口已退役。不要重新接入旧兼容；切换前仍须验证新的通用麻将配置、签发和开放房处理。
4. 新发布须同时核对房卡表、房卡 policy registry、确定的收费绑定以及大结算同规则续开。
   旧已扣款/保留款按原始账单、请求幂等键及 policy 结算或退回，不按 1000 重算。
   旧大结算若要新开，应从已认证旧房锁定选项迁入新 1000 的新签发规则、费用和版本，
   已签发旧房/旧座票继续原房，不能用同一房号或旧请求 ID 伪造 1000 新房；
   旧 1001 再开新桌的逻辑未完成此转接，未改动其现役行为。

## 独立只读预检

以下是供发行人评审的查询，**不是迁移脚本，不在服务启动时运行**：

```sql
SELECT game_id, game_code, family_code, provider_key, status
FROM aoo_game_catalog WHERE game_id=1000
 OR game_code='mahjong1000' OR provider_key='catalog.mahjong1000';

SELECT game_id, play_version, release_id, index_generation, lifecycle_state
FROM aoo_compiled_room_create_index WHERE game_id=1000;

SELECT play_code, game_id, play_version, release_id, index_generation, status
FROM aoo_room_card_play_registry WHERE game_id=1000 OR play_code='mahjong1000';

SELECT COUNT(*) AS old_open_without_pin
FROM aoo_hall_room h
LEFT JOIN aoo_hall_room_configuration_snapshot s ON s.room_id=h.room_id
WHERE h.game_id=1001 AND h.play_version='chengdu1001-v1.0.0'
 AND h.state IN ('CREATING','OPEN','PLAYING') AND s.room_id IS NULL;

SELECT game_id, play_version, state, COUNT(*) AS total
FROM aoo_hall_room
WHERE (game_id=1001 AND play_version='chengdu1001-v1.0.0')
   OR (game_id=1000 AND play_version='mahjong1000-v1.0.0')
GROUP BY game_id, play_version, state;
```

新 code/provider 全局唯一。若未来简阳也要在持久层使用 1001，
旧行已有 FK，先另做独立历史身份承载设计；本候选不分配简阳运行号。

## 写入及回退顺序（需独立批准）

新身份、规则、费用、包路由和锁级兼容经验证后，按现有正式发布流水线新增
1000 的不可变版本/索引/发布记录；与旧路径并行预置但不出现在开房入口。
新开房切换用原子比较版本（旧 tuple+release+generation+sourceHash 精确校验）；
配置和服务镜像必须使用同一签发代次。仅切新房 admission 和大厅/俱乐部模板的新建指针。
不改旧房、旧规则锁、快照、回放帧、回放码、结算、原账单和历史计费策略。
回退是撤 1000 新建、恢复同一版本的 1001 旧指针，不删除 1000 的房/账/回放或更改两边的历史 ID。
需要保留两边的运行读取工件，直至不再有已创建房或留存数据要求。

隔离验收：新正式清单/新配置配对、缺签名和过期配置拒绝；1000 初建/计费幂等；
1001 和 1000 各有已有房时断线重连、开始/续局、解散、一致结算与授权回放；
同规则续开指向当前正式身份；更换代码后老模板、异玩法和未来简阳不会被错误分类；
回退后两个身份都可继续运行和结算。未具备签发和历史通道前不能宣称已上线。
