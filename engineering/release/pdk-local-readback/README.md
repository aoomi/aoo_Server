# 本机成都 2001 和凉山 2003 只读核验

在已经获准的项目本机 Game 配置只读环境内，从 Server 执行以下命令。只复用同一终端为本次查询授权提供的 AOO_LOCAL_MYSQL_HOST、AOO_LOCAL_MYSQL_PORT、AOO_LOCAL_MYSQL_DATABASE、AOO_LOCAL_MYSQL_USER、AOO_LOCAL_MYSQL_PASSWORD，不读取其他进程或服务的凭据，不回退默认角色。

    python3 -B engineering/release/pdk-local-readback/readback.py

仅向本机 127.0.0.1 的 3306 端口连接 aoo_login_local_xml_20261210。固定使用工程 DriverManagerDataSource 和本地 Maven 缓存的 Druid 1.2.28、Connector/J 26.7.0、JDK 25。先验证数据库、端口、当前身份及实例 UUID。若审查人提供独立见证，可设置 PDK_READBACK_UUID_SHA256 和 PDK_READBACK_ACTOR_SHA256 交叉验证。未提供时依然核查实际会话并记录摘要，独立身份核实留给后续审查。

原始 SQL 按摘要固定。PdkReadback.java 只扩展两条价目 SELECT 的返回列，增加 amount_minor、currency_code、policy_version、payer_mode、match_scope 和 billing_kind。五条查询共用同一个可重复读一致性只读快照，始终回滚。输出限定两个玩法当前发行及计费绑定，不访问历史价表、账务或玩家数据。查询后计算双轨摘要，成都采用 7000 XML 九档价格，分别核对清单规则与物理发行规则。旧 HALL 默认行与现行登记不匹配，锁定其原始摘要，禁止用作计价。凉山核对三个场景共 27 个计价单元，与 7001 XML 对照。成都四人价保留，不代表开放四人。

成功仅表示前像及价格复核符合预期，结果仍为 HOLD_INDEPENDENT_REVIEW。Server/work/pdk-readback 下私有目录保存 snapshot.tsv 和 comparison.json，不对外发送。无写入、账户管理、正式登记或签发功能。独立审查需检查原件、当前状态、签发源及数据角色授权，不能把本地计算当作角色证明。未识别的字段形状或前序差异会拒绝通过。价格差异需核对现役，不以旧规则覆盖。

隔离测试不使用真实账号或连接，采用合成 TSV 和 JDBC 测试替身。

    python3 -B engineering/release/pdk-local-readback/test_command.py
