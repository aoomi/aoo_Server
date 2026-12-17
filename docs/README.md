# AOO 后端目录索引

本页从配置表定位后端实现和前端资源。以正式 AOO 项目为准，不把旧 BCG、导入表或发布历史当作当前运行版本。进入源码前读 [Server 工作入口](../AGENTS.md)、[当前框架与服务入口](../../docs/skills/框架/references/server.md)；改配置时看 [玩法和房卡配置](../../docs/skills/玩法和房卡配置/SKILL.md)。

## 从配置找到模块

| 配置或业务 | 后端归属 | 前端归属与状态 |
|---|---|---|
| 玩法总表 `chessGame_1_allgame.xml` | [config/xml](../config/xml)；[Lobby](../modules/social-ops/Lobby) 读取可见目录及开房配置；已发规则还要对照 [ConfigCenter](../modules/infrastructure/ConfigCenter) 与实际发布版本 | 大厅读取当前生效目录；玩法编号、配置表编号和 Bundle 名不是一回事 |
| 所有玩法开房选项 `5000` | [公共规则 XML](../config/xml/chessRule_5000_all_game.xml)；Lobby 的 `SharedOpeningRuleBook`，不复制进地区表 | 通用开房入口；玩法差异由各玩法按配置声明 |
| 麻将 `5100`；成都地区 `1000`／房卡 `6000` | [mahjong](../modules/gameplay/games/mahjong)；`MahjongCatalogRuntimeRegistry` 装配，`MahjongRuleConfig` 读规则参数，`ChengduReferenceMahjongRuleSet` 负责相应规则实现 | [Mahjong](../../Client/assets/Games/Mahjong)；主 Bundle `games-mahjong`，`Common` 共用、`ChengDu` 专用。当前根 XML 登记记录仍带历史身份 `1001`，不是按地区表号自动改成 `1000` |
| 跑得快 `5200`；成都 `2000/7000`、凉山 `2001/7001`、内江 `2006/7006`（地区表／房卡表） | [poker](../modules/gameplay/games/poker)；共用 `PaoDeKuaiFamily`、`PdkPublishedRuleOptions`，按 `PokerCatalogRuntimeRegistry` 注册使用 `ChengduPdkRules`、`LiangshanPdkRules`、`NeijiangPdkRules` 等 | [PDK](../../Client/assets/Games/Poker/PDK)；`Common`、`LiangShan`、`NeiJiang`。成都根 XML 用 `paodekuai-common`。凉山/内江有实现和地区 Bundle，但不在现有根 XML 清单；资料表号不等于运行身份 |
| 扯旋／牛牛／金花（`2999/2998/2997` 地区表） | 各有 [cx](../modules/gameplay/games/poker/cx)／[nn](../modules/gameplay/games/poker/nn)／[zjh](../modules/gameplay/games/poker/zjh) 及各自 Provider，不塞进跑得快 | `poker-cx`／`poker-nn`／`poker-zjh`；当前根 XML 未登记这三项，不据此断言已发布或已停用 |
| 长牌；金堂考考 `5300`总规则、`3000/8000`地区／房卡 | [long-card](../modules/gameplay/games/long-card) 为长牌类别；考考在导入清单，未核到该身份的运行注册，不建空模块或假入口 | `LongCard/Common` 为现有共享 Bundle，不据此标记金堂考考已接入 |
| 简阳／内江麻将（地区表 `1001/1002`） | 先核发布身份及 Provider，再区分共享引擎和地区实现；测试类不能证明生产接入 | 仅表或测试不视为存在对应地区 Bundle；勿将简阳表 `1001` 与历史成都运行身份混为一谈 |

- **公共能力**：`modules/common`、`modules/infrastructure` 保持原边界；`modules/social-ops` 放大厅、俱乐部等；`modules/user-domain` 放账号、计费等。房卡表是计价数据，扣退仍归 `Billing`；俱乐部分账归 `Club`，不塞进玩法模块。
- **配置不是发布**：根 `config/xml/` 是 XML 加载入口；`config/xml/imports/` 是资料副本，不被根目录扫描。已开房及回放按原身份与签发快照读取；根目录资料、源码、构建产物和运行版本分别核。
- **发布与历史**：`database/`、`release-input/`、`protocol/`、`deploy/` 分别归数据迁移、发布输入、协议和部署；兼容模块、旧快照、测试、`target/`、`logs/`、`work/` 不当成现役业务合并。`.direct-lock*` 单列为协作记录，不能按名字认定无用。

## 按什么顺序归位

1. 从总表行追到地区表、类别规则表和房卡表，再按完整运行身份核 Provider、前端 Bundle、老房和回放。共用代码留类别内，只有真实地区差异才进地区目录；地区命名语义与前端一致，不要求 Java 包名、Maven 模块名和 Cocos 路径相同。
2. 第一批候选是跑得快的地区规则类：凉山、内江已有独立规则实现，可以各自归类，公共结算和引擎仍共用。两文件路径被 `database/bootstrap/manifest.json` 和 `release-input/current32/` 点名，当前空库输入校验已报 `schema drift`，本批没有移动代码、改清单、清锁或改配置。
3. 等隔离的发布基线可验证，再逐批改引用。每批查 Maven、Provider/SPI、反射与脚本路径、发布输入；隔离编译打包后走开房、重连、结算和旧回放。改前后规则值、房卡和协议必须一致。验不完不清旧入口，不在当前服务上试，不修改签发记录。

### 凉山／内江隔离试迁移

- 在副本把 `LiangshanPdkRules.java`、`NeijiangPdkRules.java` 分别放到 `poker/liangshan/`、`poker/neijiang/`，Java 包名保持不变。试过改成新 Java 包，会破坏包内可见性；不要为迁目录扩大接口。
- Java 25 离线重编，104 个生产类、36 个测试类和 1 个资源字节一致。重点地区/注册/旧快照用例 26/26；全量迁前迁后均 168/185，通过与 17 个既有失败逐项一致。额外跨进程恢复 3 份合成已开局快照，规则和状态一致。
- 原路径在 17 份配置或清单及 1 个发行投影脚本中有引用；B0 与签发还会校验实际文件路径。须以新版本走受支持的物理路径映射，重过空库与发布校验，再考虑移动正式目录；旧签发文件不回写。当前未签发、未重启、未修改运行代码。
