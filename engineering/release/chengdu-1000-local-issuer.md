# 成都 1000 本机 XML 发行入口

本工具只处理以 2026-12-10 联合清单为前序的成都 1000 单次迁移。命令在工程根目录执行。固定工作目录为 `work/scratch/mahjong1000-identity-issuance-prep`。

1. `python3 -B Server/engineering/release/issue-chengdu-xml.py inspect` 检查前序、提案、编译结果、麻将 JAR、XML、服务端和客户端审查件，确认其余 31 项未改变。
2. 核对本机迁移任务的实际项目所有者授权、执行工具及系统操作用户。此固定批次沿用既有 XML 授权范围，工具记录其自身名称和当前用户，不以运行用户名替代审批。独立复核以客户端批准的精确摘要为准。
3. `python3 -B Server/engineering/release/issue-chengdu-xml.py preview` 在内存中生成预期字节，仅输出待审批摘要。审核者独立比对真实发行记录、编译材料和摘要。客户端沿用 `approvedMahjong1000` 双摘要授权，记录格式为 JSON 对象列表，字段为 edition、manifestSha256、registrySha256。发行工具不能编辑该列表。通过独立审核后，运行 `python3 -B Server/engineering/release/issue-chengdu-xml.py check-consumers` 在临时目录复验客户端与服务端投影器，结束时清理。
4. 由数据库登记流程事务写入真实本机 STAGED 记录。运行 `python3 -B Server/engineering/release/issue-chengdu-xml.py check-registration` 核对五表真实登记、批次、来源、快照哈希、事务 UUID 及提案摘要。
5. `python3 -B Server/engineering/release/issue-chengdu-xml.py issue` 在授权摘要及登记检查通过后调用客户端校验器与服务端 Ruby 投影器，均通过方可在工作目录下新增 `issued-1000-r2`。保留现有输出。使用同路径脚本的 `verify` 子命令复查。
6. 发行文件不自动更新数据库指针或重启服务。按同批迁移计划完成切换与回退核验。

本入口不创建发行凭证、签名密钥或批准记录。离线预检与旧前序投影成功不代表新版本可运行。

## 提供方修订 r2

旧目录 `issued-1000` 保留作未激活历史证据。仅使用 `issued-1000-r2` 和 `provider-revision-2/review.json` 指定的麻将 JAR。修订包含恢复时的权威玩法版本检查。重新编译的 XML 全对象、已登记的数据库快照和编号保持一致。
