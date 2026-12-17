# 1 号表派生开房目录：仅本机测试发行候选，不接现役入口

此文件和工具目前不操作数据库、账号、服务、端口或现役 Active 指针。用户批准的第一款只有冕宁 1004，其他新条目在诊断列说明原因，不进入候选目录。原有 canonical 32 和 local-mirror 的原锚、发布流程和记录不改，不将本试验变成生产签发。

## 代码入口和独立契约

- room-opening-publication-v2.py 的 prepare 从实际 Server/config/xml/chessGame_1_allgame.xml 读取唯一启用列表；给已批准业务行补地区、玩法规则、5000 开房规则和房卡表。旧 32 使用原封存档，不把只有成都两条的 XML 误成原 32 的身份册。
- 已编译 Provider 与客户端资源的事实由构建阶段生成 AOO_LOCAL_ROOM_OPENING_COMPILER_RECEIPT_V2。事实含精确 1004 元组、Provider/客户端产物摘要、实际规则源摘要、可选人数×局数、费用和输入文件摘要；编译器不带第二份手填名单。未接实现的条目不能补一个签名就生效。
- prepare 的请求状态为 PENDING_APPROVED_ISSUER_NOT_CONSUMABLE。它不是本地或生产信任。1 号表不能手填 releaseId、indexGeneration、端点、包哈希或信任。
- verify 要求发行维护方先通过可信安装渠道将独立本机只读公钥锚和策略安装到 config/room-opening-v2-trust/。策略将 purpose 固定 AOO_LOCAL_ROOM_OPENING_TRUST_V2、scope 固定 LOCAL_TEST_ACCOUNTS_ONLY、算法固定 ES256-DER，PIN 为真实公开 PEM 文件 SHA-256。此目录目前不存在；不得从 HTTP、预览票、自报公钥、环境变量或本候选测试密钥取得信任。
- 授权发行端验配置、真正 Provider/客户端渲染包摘要和碰撞后，用独立用途签发 AOO_LOCAL_ROOM_OPENING_ISSUANCE_V2：绑定请求精确字节摘要、前序正式清单摘要、许可范围、有效期、单调发版代次和 releaseId/indexGeneration。两号不可与任一原32碰撞。macOS 工具按已固定的 P-256 公钥核 OpenSSL ECDSA SHA-256 DER 签名；不能把它描述为旧生产包装工具的现役算法。客户端如用 WebCrypto，需要现有已审阅的 ES256 DER→P1363 或共同约定的包装，仍必须验证原字节、固定公钥和用途。
- 房间建立锁记录 gameId/gameCode/playVersion/classificationRegionCode/releaseId/indexGeneration/sourceHash/edition 与 room 实例。按旧房加入或重连应通过授权的房间详情/active 响应、验证相应历史发布档，而不是向最新目录借同名玩法的规则。旧局结算或房卡不重算。
- compare_and_stage 只产生 STAGING_CANDIDATE_READY_NOT_ACTIVE 的可审查决策，不调用系统启动重启、没有自动部署。实际运行时必须接使用同一信任验证器的 Hall 与 Gateway 版本、编译 Cocos 前端并合并唯一源生成的协议。原有 current32 源发行脚本本身不能扩集。

## 本机物理重启与回退门槛

1. 先核实际运行包和冻结配置、数据库和进程身份；不要假定正在运行的是工作目录。未经合规签发或没有完整运行接入时，仅执行准备/隔离验收。当前已登记名单不因此自动开放 1004。
2. 新目录含已验签 manifest 和无变更的原 32 归档，先启动新进程，隔离验证完整 HTTP 目录/规则、包绑定、网关房票双席以及真实结算/回放/扣卡/退出等目标覆盖。仅开发合成账户签发不允许真实用户加入或收费。手机 LAN Secure Context 和原 native 接入另见集成门。
3. 真实重启切换必须具备在老房仍由旧进程承载的并行/排空能力；没有安全接管就先让正在玩的房自然结束。核两端同一代次、就绪探针来源和绑定摘要。旧服务保持直到新代读回正确且确认无风险，在单写发布锁内做 compare-and-swap 原子切换；中途失败不替换 Active、不动数据库、不停止旧服务。
4. 存档不可变的旧版程序、规则、支付凭据和回放；回退只把新房指针切回上一个已核签发版本，不改房间快照或账单。若新版本已经有用户开房，仍保留该版规则和网关，允许自然结束；不能全量回滚/重算。配置关闭只撤销未来新房，不销毁已有房。
5. 主预览的旧镜像启用 LAN；不能拿独立回环试验的合成能力、开发密钥或跳过签名来对接它。正式接入后分别做 Mac loopback、手机可信 origin 和物理机实际连通验证。

## 手机主预览的可信验签门

已在独立 Chrome 和桌面 WebKit 对同一实际 Creator 服务做只读 HEAD（两个源均返回 200），再用同 origin 的隔离静态页核浏览器安全上下文与真实 P-256 WebCrypto 签验，不加载游戏、不登录、不读签发密钥：

| 源 | Chrome / WebKit | 结论 |
|---|---|---|
| http://127.0.0.1:7457 | secureContext 与 crypto.subtle 都可用；临时 P-256 正签通过，改包拒绝 | 只证明本机回环验签能力 |
| http://192.168.1.144:7457 | secureContext=false、crypto.subtle 不可用 | 手机主预览现址不能走本候选 WebCrypto 验签；没有测试物理 iPhone |

联测前需使用 iPhone / 微信实际信任的 HTTPS 源，或纳入项目已经批准并审计的、始终用内置固定公钥的等价验签方案；没有这两项就隐藏新目录/明确说明验证不可用。不因 HTTP 关闭校验，不从配置或网络响应接受自报公钥，不把回环测过说成手机接通。没有将版本检查、域名发现或临时隔离发布公钥装作此签发的正式信任锚。

## 安全范围与复跑

当前仓只新增工具和候选测试，没有改实际 1 号表、价格、地区规则、生产发布链、公共网络、房间协议或启动脚本。额外目录的一键试验会真正启动/关闭它自己新开的 Mac 回环 JVM，因果验证最佳版两次切换、中间缺价和签后改包失败、保持旧 PID 和旧版锁；证明与实际现役服务严格区分。原生 Cocos 开房和双座此前只在合成宿主通过，当局准备/退出/收费/结算和回放未连主服务测试。

运行候选单元测试（其 P-256 自测钥匙在独立临时目录中，自动销毁）：

    PYTHONDONTWRITEBYTECODE=1 python3 engineering/tests/tool-inputs/test-room-opening-publication-v2.py

单独对正式表生成**无签发、不会生效**的准备请求：

    staging=$(mktemp -d /tmp/aoo-room-opening-v2-XXXXXX)
    python3 engineering/local-dev/tool-inputs/room-opening-publication-v2.py --server "$PWD" prepare --output "$staging/request.json"

未出现经授权的本机公钥、编号登记、签发回执和实际同版消费方式时，不执行真实重启。
