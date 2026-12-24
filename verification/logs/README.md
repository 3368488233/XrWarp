# 验证日志归档说明（r20）

自 2026-12-23 第二轮仓库 100 分整改（r15）起，本目录只保留**可由入库源码与声明命令复现的摘要级门禁/矩阵记录**（结论、测试数、门禁结果、时间与产物哈希）；r17 按 P3-4 进一步把 r15/r16 的 10 个约 83 KB 完整构建日志压缩为摘要级记录，目录体积约 248 KB（<500 KB）。更早的 `r14-*`、`r13-*`、`r12-*` 等旧日志及服务端逐会话原始日志已从 main 移除，需要追溯时使用 `git show <历史提交>:verification/logs/...`；每轮 CI 的完整构建、surefire/JaCoCo、真实服务端/机器人、存储冒烟与领地矩阵日志通过 `.github/workflows/ci.yml` 与 `release.yml` 的 artifact 上传，不入库原始大日志。

## 本轮门禁与矩阵日志（2026-12-24 r20）

- `r20-m310-jdk21-verify.log`：Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml clean verify`，**313 tests** / 0 failures / 0 errors / 0 skipped，JaCoCo、SpotBugs 0、OSV、LICENSE、文档路径与 `ArchitectureGuardTest`（`PaidRtpJournal` 637 行）全部通过，BUILD SUCCESS。
- `r20-m310-jdk17-verify.log`：Maven 3.10.0 + JDK17 同一命令，313 tests，BUILD SUCCESS；JDK17 javac 产出的 JAR SHA-256 为 `27e2d797e05f83b6b2963d849842336cd28a42e4737c80a2d5aa160ce88064da`（与 JDK21 字节码不同，发布/复现哈希以 JDK21 为准）。
- `r20-m3916-jdk21-verify.log`：Maven 3.9.16 + JDK21 同一命令，313 tests，BUILD SUCCESS；`r20-effective-pom.txt`：`exec-maven-plugin` 唯一声明 1 次，executions 为 `verify-shaded-license, osv-vulnerability-scan, security-frozen-dependencies`。
- `r20-mvnw-version.log`、`r20-mvnw-jdk21-verify.log`：`./mvnw -v` 与 `./mvnw -B clean verify` 实际 Maven 3.9.16，313 tests，BUILD SUCCESS。
- `r20-m310-jdk21-security-verify.log`：`-Psecurity clean verify`，输出“SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）”，SpotBugs 0，313 tests，BUILD SUCCESS。
- `r20-license-verify.log`、`r20-osv.log`、`r20-lgpl-sha256.log`、`r20-mcdata-sha256.log`、`r20-tracked-binaries.txt`、`r20-doc-paths.log`：LICENSE 校验通过；OSV 4 个运行时依赖 0 漏洞；LGPL 重定位源码 OK；协议数据归档重建 OK；文档路径无失效引用。
- `r20-ci-server-matrix.log`：真实服务端矩阵 Paper 26.4-71 + Folia 26.3-31 全部 PASS；`classify-server-matrix-failure.sh` 分类为 75（协议/环境，仅可重试一次）与 1（插件断言失败，不重试）并保留 attempt 日志。
- `r20-claim-matrix.log`：默认 all 矩阵在本地授权 Lands 9.3.0 + 五个公开领地插件与 Vault/SPI 真实环境全部 PASS；`r20-lands-boundary.log` 记录公开 CI 缺授权 JAR 诚实 SKIP 退出 0 与 `XRS_REQUIRE_LANDS=1` 私有门禁缺失阻断退出 1。
- `r20-vault-matrix.log`：真实 Paper 26.4-71 + Vault 1.7.3 + EssentialsX 2.22.1 与独立 PluginClassLoader 第三方 SPI 提供者四场景全部 PASS。
- `r20-cross-server-matrix.log`：共享库三节点、Redis HMAC-SHA256/时间窗/nonce/认证加固/真实 Redis PubSub 全部 PASS。
- `r20-storage-smoke.log`：MySQL 8.4.7 与 MariaDB 11.4.14 真实外部数据库建表迁移、首登 `PENDING+DONE`、跨服审计 `SUCCESS` 全部 PASS。
- `r20-github-actions-ci.txt`：GitHub Actions CI run `51493381097`（83f9860，attempt 1）9/9 jobs success、最终文档树 run `51496062678`（185110c，attempt 2）9/9 jobs success（313 tests）；如实记录 `51490316008`（267bdf4）attempt 1 的 JDK17 wrapper Maven Central 429 与新增 `PaidJournalResumeTest` 200ms 注入写超时在 CI 负载下误超时（提交 `83f9860` 调整为 5000ms 注入窗口、不弱化断言），`51496062678` attempt 1 的既有异步时序/Docker Hub 403/vault matrix 等待超时，以及 `51488237106`（79d044e，attempt 2）attempt 1 既有 `WorldFirstEntryServiceTest` 时序失败与 rerun 结果。
- `r20-github-actions-release.txt`：最终 Release run `51498268251`（tag `v2.3.5` 对象 `739239f` → `185110c`，attempt 3）8/8 作业 success，Release id `495569010` 资产哈希（JAR `3692a92e…8dc6`、source zip `9e3697b6…3659`、SHA256SUMS `d5bb52d4…76fa`）；保留此前 run `51488362528` 记录并如实记录本次 attempt 1/2 Maven Central 429 限流。
- 外部边界（未伪装为 PASS）：Lands 授权 JAR 因商业许可不公开分发，公开 CI 不覆盖；OS 内核阻塞 `fsync` 线程不可强杀（提供可配置超时与 `journal resume` 受控恢复）；JitPack 旧 `v2.3.5` 缓存需登录清理。

## 本轮门禁与矩阵日志（2026-12-23 r19）

- `r19-m310-jdk21-verify.log`：Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml clean verify`，303 tests / 0 failures / 0 errors / 0 skipped，JaCoCo 全门槛、SpotBugs 0、OSV 4 依赖 0 漏洞、LICENSE 通过、BUILD SUCCESS。
- `r19-m310-jdk17-verify.log`：Maven 3.10.0 + JDK17 同一命令，303 tests，BUILD SUCCESS。
- `r19-m3916-jdk21-verify.log`：Maven 3.9.16 + JDK21 同一命令，303 tests，BUILD SUCCESS；`r19-effective-pom.txt`：`exec-maven-plugin` 唯一声明 1 次，executions 为 `verify-shaded-license, osv-vulnerability-scan, security-frozen-dependencies`。
- `r19-mvnw-jdk21-verify.log`：`./mvnw -B clean verify` 实际运行 Maven 3.9.16，303 tests，BUILD SUCCESS。
- `r19-m310-jdk21-security-verify.log`：`-Psecurity clean verify`，输出“SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）”，`BugInstance size is 0`，303 tests，BUILD SUCCESS。
- `r19-license-verify.log`、`r19-osv.log`、`r19-lgpl-sha256.log`、`r19-mcdata-sha256.log`、`r19-tracked-binaries.txt`：LICENSE 校验通过（NOTICE 2.3.5 与 pom 一致）；OSV 4 个运行时依赖 0 漏洞；LGPL 重定位源码 zip `OK`；`build-mcdata.sh` 重建 2 个固定协议归档均 `OK`；入库二进制清单 5 项。
- `r19-doc-paths.log`：`bash verification/check-doc-paths.sh` 输出“无失效相对路径：README.md、VERIFICATION.md”。
- `r19-storage-smoke.log`：本地真实 MySQL 8.4.7（3306）与 MariaDB 11.4.14（3308，tar.gz SHA-256 `6fa13ea1…a0d`，`SELECT VERSION()`=`11.4.14-MariaDB`）存储冒烟均 `Tests run: 1, Failures: 0, Errors: 0, Skipped: 0`、`BUILD SUCCESS`、`XRW2-EVIDENCE real-db: backend=mysql/mariadb schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS`。
- `r19-claim-matrix.log`：`XRS_CLAIM_PROVIDERS=all` 真实 Paper 26.4-71 六插件矩阵 PASS：WorldGuard 7.0.22（+WorldEdit 7.4.7-beta-01）、Towny 0.103.2.0、GriefPrevention 16.18.8、Residence 6.0.4.2（+CMILib 1.6.1.5）、RedProtect 8.1.4、Lands 9.3.0（本地已授权 JAR，固定 SHA-512 校验）；每项均真实加载、provider 可用、领地覆盖 `/xrwarp rtp` 拒绝且坐标不变、删领地后 RTP 成功改变落点（距离 9.49–20.52 格）；公开 CI 无 Lands 授权 JAR 时显式 `SKIP provider=lands reason=licensed_jar_unavailable` 并写 `skipped.txt`/summary，不冒充执行。
- `r19-vault-matrix.log`：真实 Paper 26.4-71 + Vault 1.7.3 + EssentialsX 2.22.1 与独立 PluginClassLoader 第三方 SPI 提供者四场景 PASS：essentials（扣费 1000→900 + 余额 50 拒绝）、spi-true（`Boolean.TRUE` + `boolean-means: charged` → 凭据 `java.lang.Boolean:true` 落 WAL → `REFUNDED` 余额恢复 1000 + `DEPOSIT_OK`）、spi-notcharged（`NOT_CHARGED`→`FAILED`、余额 900、不退款）、spi-unknown（`UNKNOWN` 保留 `BEGIN` 未决、余额 900、不存款）；该矩阵由 `run-ci-claim-matrix.sh` 默认 all 入口自动调用。
- `r19-jitpack-consumer.log`：JitPack 公共构建配置 `jitpack.yml`（JDK17，`./mvnw -B -DskipTests -Dexec.skip=true install` 发布原始 POM，公共坐标 `com.github.3368488233:XrWarp:2.3.5-r19`）验证记录：提交坐标与 tag `2.3.5-r19` 构建成功、原始 POM 的 `paper-api` 为 `provided`、POM/JAR HTTP 200、干净本地 Maven 仓库外部消费者工程引用 `provided` 依赖在线/离线编译 `WithdrawalQuery` 实现 `BUILD SUCCESS`；同时如实记录旧 tag `v2.3.5` 的 JitPack 失败缓存边界。
- `r19-github-actions-ci.txt`：GitHub Actions CI run `51374635823`（`main @ 0e7e205`）真实运行记录：attempt 1 仅 Folia 机器人命令树包解析偶发异常、attempt 2 全 9 作业 success，claim 作业日志明确五个公开领地插件 PASS、Lands 显式 SKIP、Vault 四场景 PASS。
- `r19-github-actions-release.txt`：tag `v2.3.5` Release run `51377373754` 8 作业全 success、Release id `494866776`、三资产哈希与下载校验记录；JitPack 坐标复验为 `2.3.5-r19`（见 `r19-jitpack-consumer.log`）。
- 最终可复现 JAR：`target/XrWarp-2.3.5.jar`，5,823,499 字节，SHA-256 `e0e1aaae03f58d2f9cb179f739acadf2a70c7d06043b73f66fad975f2af58e17`。

## 本轮门禁与矩阵日志（2026-12-23 r18）

- `r18-m310-jdk21-verify.log`：Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml clean verify`，`302 tests / 0 failures / 0 errors / 0 skipped`，JaCoCo 全门槛通过、SpotBugs 0、OSV 4 依赖 0 漏洞、LICENSE 通过、BUILD SUCCESS，无 `must be unique`。
- `r18-m310-jdk17-verify.log`：Maven 3.10.0 + JDK17 同一命令，302 tests，BUILD SUCCESS。
- `r18-m3916-jdk21-verify.log`：Maven 3.9.16 + JDK21 同一命令，302 tests，BUILD SUCCESS；`r18-effective-pom.txt`：`exec-maven-plugin` 唯一声明 1 次，executions 为 `verify-shaded-license, osv-vulnerability-scan, security-frozen-dependencies`。
- `r18-mvnw-jdk21-verify.log`、`r18-mvnw-version.log`、`r18-mvnw-download-test.log`：`./mvnw -B clean verify` 实际运行 Maven 3.9.16、302 tests；全新 HOME 下载 Maven 3.9.16 经 SHA-512/SHA-256 校验后解压。
- `r18-m310-jdk21-security-verify.log`：`-Psecurity clean verify`，输出“SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）”，`BugInstance size is 0`，302 tests，BUILD SUCCESS。
- `r18-license-verify.log`、`r18-osv.log`、`r18-lgpl-sha256.log`、`r18-mcdata-sha256.log`、`r18-tracked-binaries.txt`：LICENSE 校验通过（NOTICE 2.3.5 与 pom 一致）；OSV 4 个运行时依赖 0 漏洞；LGPL 重定位源码 zip `OK`；`build-mcdata.sh` 重建 2 个固定协议归档均 `OK`（SHA-512 上游包复用）；入库二进制清单 5 项。
- `r18-doc-paths.log`：`bash verification/check-doc-paths.sh` 输出“无失效相对路径：README.md、VERIFICATION.md（已校验 205 个引用）”。
- `r18-mysql-missing-args.log`：`-Dxrwarp.real.mysql.exclude=none -Dtest=MySqlRealServerTest test` 缺参数退出码 1，输出含必需/可选系统属性、示例命令与 CI 强制真实执行说明的 `IllegalStateException`。
- `r18-storage-smoke.log`：真实 MySQL 8.4.7 与 MariaDB 10.11.20 存储冒烟均 `XRW2-EVIDENCE real-db: backend=mysql/mariadb schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS`、`Tests run: 1` PASS；CI 以 `mysql:8.4` 与 `mariadb:11.4` service 运行同一脚本。
- `r18-claim-matrix.log`：真实 Paper 26.4-71 + WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01 矩阵 PASS（provider 可用、区域内 `rtp` 拒绝且坐标不变、删区后落点变化 23.35 格）；Lands/Towny/GriefPrevention/Residence/RedProtect 无真实矩阵、仅单元测试覆盖的边界已写入 README/VERIFICATION/REMEDIATION_REPORT。
- `r18-ci-server-matrix.log`：官方固定 SHA-256 的 Paper 26.4-71 与 Folia 26.3-31 无头矩阵全 PASS（API 签名 3 项、插件加载、机器人进服、首次落点/坐标、未授权 OP 拒绝、命令可见性、RTP 落点变化、RCON/控制台 status、reload、授权 send）。`run-ci-server-matrix.sh` 对权限探针/命令可见性最多 2 次 ×15 秒等待仍强制断言拒绝或提示消息，失败时归档服务端/机器人日志；`mvnw` 对 Maven Central 429 退避重试并回退 Apache 官方镜像（仍 SHA-512/SHA-256 校验）。
- `r18-cross-server-matrix.log`：三节点跨服协议 + 真实 Redis 冒烟 `Tests run: 2` PASS，含 `XRW2-EVIDENCE three-node` 与 `redis-auth`（HMAC-SHA256、常量时间、伪造/错密钥/过期/重放拒绝、弱密钥 fail-closed）。
- 最终可复现 JAR：`target/XrWarp-2.3.5.jar`，5,820,794 字节，SHA-256 `25728a46ec07122c77394dacdb3b2fadbf2c087714999fbbb93bb37d9db07dba`（Maven 3.10.0/JDK21、Maven 3.9.16/JDK21、mvnw 三次一致）。
- `r18-github-actions-ci.txt`：最终 GitHub Actions CI 运行 run `51340457199`（`main @ d9090d5`）completed/success，9 作业全 success（四组 Verify & Security、`mcdata-repro`、`storage-smoke` 真实 MySQL 8.4 + MariaDB 11.4 service、`claim-matrix`、`server-matrix`、`cross-server-matrix`），12 artifacts；文件内摘录下载 artifact 核验的 storage/claim/server/cross-server 真实证据行（含 Paper/Folia 完整 PASS 摘要）。
- `r18-github-actions-release.txt`：真实 tag `v2.3.5`（对象 `cc7b8959…` → `d9090d5`）触发的 Release run `51341380325` completed/success，8 作业全 success，Release id `494616848`；三资产下载校验（JAR 5,820,794 字节 SHA-256 `25728a46…7dba`、source zip 7,782,493 字节 SHA-256 `eb0007ac…9b93`、`SHA256SUMS.txt` 173 字节）`sha256sum -c` 2 项 OK、JAR 与本地逐字节一致且许可证通过；同时如实记录前序失败 run 的修复提交。

## 历史轮 r17 门禁与矩阵日志（2026-12-23，保留追溯）


- `r17-m310-jdk21-verify.log`：Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml clean verify`，`295 tests / 0 failures / 0 errors / 0 skipped`，JaCoCo、SpotBugs 0、OSV 4 依赖 0 漏洞、许可证通过，BUILD SUCCESS，无 `must be unique`。
- `r17-m310-jdk17-verify.log`：Maven 3.10.0 + JDK17 同一命令，295 tests，BUILD SUCCESS。
- `r17-m3916-jdk21-verify.log`：Maven 3.9.16 + JDK21 同一命令，295 tests，BUILD SUCCESS。
- `r17-mvnw-jdk21-verify.log`、`r17-mvnw-version.log`、`r17-mvnw-download-test.log`：`./mvnw -B clean verify` 锁定并实际运行 Maven 3.9.16 的版本输出、缓存复用与干净 HOME 下载后 SHA-512/SHA-256 校验解压实测，295 tests。
- `r17-m310-jdk21-security-verify.log`：`mvn -B -s .mvn/settings.xml -Psecurity clean verify`，额外执行 `security-frozen-check.sh`，输出“SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）”，SpotBugs Medium 0，295 tests，BUILD SUCCESS。
- `r17-effective-pom.txt`：`mvn help:effective-pom` 过滤结果，`exec-maven-plugin` 唯一声明（1 次）并含 `verify-shaded-license`、`osv-vulnerability-scan`、`security-frozen-dependencies` 三个 execution。
- `r17-license-verify.log`：`bash verification/verify-license.sh target/XrWarp-2.3.5.jar` 输出 LICENSE 校验通过（NOTICE 版本 2.3.5 与 pom 一致）。
- `r17-osv.log`：`bash verification/security-scan.sh target/runtime-dependencies.txt` 输出 OSV 依赖漏洞扫描通过（4 个依赖 0 漏洞）。
- `r17-lgpl-sha256.log`、`r17-mcdata-sha256.log`、`r17-tracked-binaries.txt`：LGPL 重定位源码包 SHA-256 校验、`bash verification/build-mcdata.sh && sha256sum -c verification/mcdata/SHA256SUMS` 重建并逐字节校验 2 个协议归档，以及入库二进制清单（5 个：2 个固定 Paper API JAR + 1 个 LGPL relocated zip + 2 个协议数据 tar.gz）。
- `r17-doc-paths.log`：`bash verification/check-doc-paths.sh` 输出“无失效相对路径：README.md、VERIFICATION.md”；README/VERIFICATION 所有仓库相对路径与 `git show` 历史引用均校验通过。
- `r17-storage-smoke.log`：`verification/run-ci-storage-smoke.sh` 对真实 MySQL 8.4.7 与 MariaDB 10.11.20 执行建表、迁移版本、首登 `PENDING+DONE` 与跨服审计写入，输出 `XRW2-EVIDENCE real-db: backend=mysql/mariadb schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS`，`MySqlRealServerTest` 1 test ×2 PASS；CI 以 `mysql:8.4` 与 `mariadb:11.4` 容器运行同一脚本。
- `r17-claim-matrix.log`：`verification/run-ci-claim-matrix.sh` 在真实 Paper 26.4-71 + WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01 上验证 `worldguard 可用=true`；区域覆盖时 `/xrwarp rtp` 被拒绝且坐标保持 `-2.50 -60.00 5.50`；移除区域后成功传送并改变落点至 `21.50 -60.00 2.50`（距离 24.19）。
- `r17-ci-server-matrix.log`：官方固定 SHA-256 的 Paper 26.4-71 与 Folia 26.3-31 真实服务端无头矩阵全 PASS（真实 Paper API 签名断言、插件加载、机器人首登提示与 JOIN 坐标、未授权 OP `/xrwarpadmin` 与 `/xrwarp send` 拒绝、`/xrwarp` 命令可见、RTP 坐标变化、RCON `xrwarpadmin status`、控制台 `xrwarpadmin reload`、授权后 `/xrwarp send` 提交）。
- `r17-cross-server-matrix.log`：三节点跨服协议 + 真实 Redis 7.2.5 矩阵 PASS（含弱密钥 fail-closed、HMAC/时间窗/nonce/伪造/过期/重放拒绝、真实 Redis `RedisBusRealServerTest` 2 tests）。
- `r17-github-actions-ci.txt`：GitHub Actions 真实 CI 运行记录：run `51301889176`（`main @ 37efde1`）completed/success，9 个作业全部 success（四组 Verify & Security、`mcdata-repro`、`storage-smoke`、`claim-matrix`、`server-matrix`、`cross-server-matrix`），12 个 artifact（含各矩阵日志与 JaCoCo），并摘录下载产物的真实证据行；workflow 提交 `d53692e`（ci.yml）/`37efde1`（release.yml）。
- `r17-github-actions-release.txt`：GitHub Actions 真实 Release 运行记录：annotated tag `v2.3.5`（对象 `1a484930…`）指向 `da874df`，Release run `51320977710` completed/success，8 个作业全部 success（JDK17/21 gate、`server-matrix`、`cross-server-matrix`、`mcdata-repro`、`storage-smoke`、`claim-matrix`、`Build and publish release`），4 个矩阵 artifact；Release id `494477385`，三资产 SHA-256 与下载校验结果均记录在文件内。
- 最终可复现 JAR：`target/XrWarp-2.3.5.jar`，5,804,551 字节，SHA-256 `6f5baca0312a49b641078d2f110639816651fa019712b231914d08f5ce3acfbd`；GitHub Release id `494477385` 资产与本地构建逐字节一致。

## 历史轮 r15/r16 摘要日志（2026-12-23，保留追溯）

- r16 的 10 个构建/安全/生效 POM/Wrapper 日志已按 P3-4 压缩为摘要级（`r16-m310-jdk21-verify.log`、`r16-m310-jdk17-verify.log`、`r16-m3916-jdk21-verify.log`、`r16-m310-jdk21-security-verify.log`、`r16-mvnw-jdk21-verify.log`、`r16-mvnw-version.log`、`r16-mvnw-download-test.log`、`r16-effective-pom.txt` 等），其余 r16 门禁/矩阵摘要日志保留；对应 283 tests / 89 类、JAR 5,799,786 字节 SHA-256 `043a6eda01dcb3d5d8b216b7f1d30f53e0d8e6a75ac0a7758f922746529a83c0`，详见 `VERIFICATION.md` 第 0.0.0-r16 节。
- r15 的 16 个摘要日志保留在本目录（其中 5 个完整构建日志按 P3-4 压缩为摘要）；对应 269 tests / 84 类、JAR 5,785,812 字节 SHA-256 `026151fd408eff0e16b0f7c7091bd4a9a0be46e623a30d319aeeab1a2c55395b`、tag `v2.3.5` 指向 `1963432` 与 Release id `494003653`，详见 `VERIFICATION.md` 第 0.0.0-r15 节。

历史日志说明：2026-12-22 之前各轮的原始日志及 r14 日志的哈希/发布记录见对应历史提交与 Release；本轮未重新运行的可选真实图形客户端、Velocity 代理三节点与其他领地插件集成不冒充本轮结果，见 `VERIFICATION.md` 剩余风险。