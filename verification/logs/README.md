# 验证日志归档说明（r16）

自 2026-12-23 第二轮仓库 100 分整改（r15）起，本目录只保留**当前轮可由入库源码与声明命令复现的摘要级门禁/矩阵日志**；r15 的 16 个摘要日志继续保留作历史追溯。更早的 `r14-*`、`r13-*`、`r12-*` 等旧日志及 `server-matrix-*` 逐会话原始日志已按 P2-2 从 main 移除，需要追溯时使用 `git show <历史提交>:verification/logs/...`；每轮 CI 的 `verification/logs/`、surefire 报告与 JaCoCo 报告通过 `.github/workflows/ci.yml` 的 artifact 上传。

## 本轮门禁与矩阵日志（2026-12-23 r16）

- `r16-m310-jdk21-verify.log`：Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml clean verify`，`283 tests / 0 failures / 0 errors / 0 skipped`，JaCoCo、SpotBugs 0、OSV 4 依赖 0 漏洞、许可证通过，BUILD SUCCESS，日志无 `must be unique`。
- `r16-m310-jdk17-verify.log`：Maven 3.10.0 + JDK17 同一命令，283 tests，BUILD SUCCESS。
- `r16-m3916-jdk21-verify.log`：Maven 3.9.16 + JDK21 `mvn -B -s .mvn/settings.xml clean verify`，283 tests，BUILD SUCCESS。
- `r16-mvnw-jdk21-verify.log`、`r16-mvnw-version.log`、`r16-mvnw-download-test.log`：`./mvnw -B clean verify` 锁定并实际运行 Maven 3.9.16 的版本输出、缓存复用与干净 HOME 下载后 SHA-512/SHA-256 校验解压实测，283 tests。
- `r16-m310-jdk21-security-verify.log`：`mvn -B -s .mvn/settings.xml -Psecurity clean verify`，额外执行 `security-frozen-check.sh`，输出“SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）”，SpotBugs Medium 0，283 tests，BUILD SUCCESS。
- `r16-effective-pom.txt`：`mvn help:effective-pom` 过滤结果，`exec-maven-plugin` 唯一声明（1 次）并含 `verify-shaded-license`、`osv-vulnerability-scan`、`security-frozen-dependencies` 三个 execution。
- `r16-license-verify.log`：`bash verification/verify-license.sh target/XrWarp-2.3.5.jar` 输出 LICENSE 校验通过（NOTICE 版本 2.3.5 与 pom 一致）。
- `r16-osv.log`：`bash verification/security-scan.sh target/runtime-dependencies.txt` 输出 OSV 依赖漏洞扫描通过（4 个依赖 0 漏洞）。
- `r16-lgpl-sha256.log`、`r16-mcdata-sha256.log`、`r16-tracked-binaries.txt`：LGPL 重定位源码包与 2 个固定协议数据归档（`verification/mcdata/SHA256SUMS`）SHA-256 校验，以及入库二进制清单（5 个二进制：2 个固定 Paper API JAR + 1 个 LGPL relocated 源码 zip + 2 个协议数据 tar.gz）。
- `r16-doc-paths.log`：`bash verification/check-doc-paths.sh` 输出“无失效相对路径：README.md、VERIFICATION.md”；README/VERIFICATION 所有仓库相对路径与 `git show` 历史引用均校验通过。
- `r16-ci-server-matrix.log`：官方固定 SHA-256 的 Paper 26.4-71 与 Folia 26.3-31 真实服务端无头矩阵全 PASS（真实 Paper API 签名断言、插件加载、机器人首登提示与 JOIN 坐标、未授权 OP `/xrwarpadmin` 与 `/xrwarp send` 拒绝、`/xrwarp` 命令可见、RTP 坐标变化、RCON `xrwarpadmin status`、控制台 `xrwarpadmin reload`、授权后 `/xrwarp send` 提交）。
- `r16-cross-server-matrix.log`：三节点跨服协议 + 真实 Redis 7.2.5 矩阵 PASS（含弱密钥 fail-closed、HMAC/时间窗/nonce/伪造/过期/重放拒绝、真实 Redis `RedisBusRealServerTest` 2 tests）。
- `r16-github-actions-ci.txt`：GitHub Actions 真实 CI run `51280388812`（`main @ e97187a`）API 查询整理：6 个作业（JDK17/21 × Maven wrapper-3.9.16/system-3.10.0、真实 Paper 26.4/Folia 26.3 `server-matrix`、真实 Redis `cross-server-matrix`）全部 completed/success，并附下载的 `server-matrix-logs`/`cross-server-matrix-logs` artifact 摘要。
- 最终可复现 JAR：`target/XrWarp-2.3.5.jar`，5,799,786 字节，SHA-256 `043a6eda01dcb3d5d8b216b7f1d30f53e0d8e6a75ac0a7758f922746529a83c0`。

## 历史轮 r15 日志（2026-12-23 r15，保留追溯）

r15 的 16 个摘要日志（`r15-m310-jdk21-verify.log`、`r15-m310-jdk17-verify.log`、`r15-m3916-jdk21-verify.log`、`r15-mvnw-*.log`、`r15-m310-jdk21-security-verify.log`、`r15-effective-pom.txt`、`r15-license-verify.log`、`r15-osv.log`、`r15-lgpl-sha256.log`、`r15-tracked-binaries.txt`、`r15-server-matrix.log`、`r15-cross-server-matrix.log`、`r15-github-actions-release.txt`）保留在本目录；对应 269 tests / 84 类、JAR 5,785,812 字节 SHA-256 `026151fd408eff0e16b0f7c7091bd4a9a0be46e623a30d319aeeab1a2c55395b`、tag `v2.3.5` 指向 `1963432` 与 Release id `494003653`，详见 `VERIFICATION.md` 第 0.0.0-r15 节。

历史日志说明：2026-12-22 之前各轮的原始日志及 r14 日志的哈希/发布记录见对应历史提交与 Release；本轮未重新运行的可选 Velocity 代理端到端、外部 MySQL/MariaDB 与真实领地插件集成不冒充本轮结果，见 `VERIFICATION.md` 剩余风险。
