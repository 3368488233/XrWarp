# 验证日志归档说明（r15）

自 2026-12-23 第二轮仓库 100 分整改（r15）起，本目录只保留**当前轮可由入库源码与声明命令复现的摘要级门禁/矩阵日志**（16 个文件，约 472 KB）。历史 `r14-*`、`r13-*`、`r12-*` 等旧日志及 `server-matrix-*` 逐会话原始日志已按 P2-2 从 main 移除，不再随仓库重复入库；需要追溯时使用 `git show <历史提交>:verification/logs/...`，后续每轮 CI 的 `verification/logs/`、surefire 报告与 JaCoCo 报告通过 `.github/workflows/ci.yml` 的 `verification-logs-*` / `jacoco-*` artifact 上传。

## 本轮门禁与矩阵日志（2026-12-23 r15）

- `r15-m310-jdk21-verify.log`：Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml clean verify`，`269 tests / 0 failures / 0 errors / 0 skipped`，JaCoCo、SpotBugs 0、OSV 4 依赖 0 漏洞、许可证通过，BUILD SUCCESS，日志无 `must be unique`。
- `r15-m310-jdk17-verify.log`：Maven 3.10.0 + JDK17 同一命令，269 tests，BUILD SUCCESS。
- `r15-m3916-jdk21-verify.log`：Maven 3.9.16 + JDK21 `mvn -B -s .mvn/settings.xml clean verify`，269 tests，BUILD SUCCESS。
- `r15-mvnw-jdk21-verify.log`、`r15-mvnw-version.log`、`r15-mvnw-download-test.log`：`./mvnw -B clean verify` 锁定 Maven 3.9.16 的版本输出、缓存复用与干净 HOME 下载后 SHA-512/SHA-256 校验解压实测。
- `r15-m310-jdk21-security-verify.log`：`mvn -B -Psecurity clean verify`，额外执行 `security-frozen-check.sh`（依赖冻结/无 SNAPSHOT/5 个入库二进制 SHA-256），SpotBugs Medium 0，269 tests，BUILD SUCCESS。
- `r15-effective-pom.txt`：`mvn help:effective-pom` 过滤结果，`exec-maven-plugin` 唯一声明（1 次）并含 `verify-shaded-license`、`osv-vulnerability-scan`、`security-frozen-dependencies` 三个 execution。
- `r15-license-verify.log`：`bash verification/verify-license.sh target/XrWarp-2.3.5.jar` 输出 LICENSE 校验通过。
- `r15-osv.log`：`bash verification/security-scan.sh target/runtime-dependencies.txt` 输出 OSV 依赖漏洞扫描通过（4 个依赖 0 漏洞）。
- `r15-lgpl-sha256.log`、`r15-tracked-binaries.txt`：LGPL 重定位源码包 SHA-256 锁定校验与入库二进制清单。
- `r15-server-matrix.log`：Paper 26.4 + Folia 26.3 真实服务端/客户端矩阵全 PASS 摘要（首登落点、命令可见性、RTP 坐标变化、2 秒延迟 RTP、未授权 OP send 拒绝与授权提交、admin status/reload、退服重进、首登 DONE=1/H2）。
- `r15-cross-server-matrix.log`：三节点跨服协议 + 真实 Redis 7.2.5 矩阵 PASS（含错误口令、错误 ACL 用户名、越界 database、PUBLISH 拒绝与 fail-closed）。
- `r15-github-actions-release.txt`：GitHub 提交 `7046452`/`4668774`/`0de26fa`/`1963432`、CI run `51245063274` 四矩阵 success、tag `v2.3.5`、Release run `51245650197` success、Release id `494003653` 与 JAR/source zip/SHA256SUMS 哈希记录。

历史日志说明：2026-12-22 之前各轮的原始日志及 2026-12-23 上一轮 r14 日志的哈希/发布记录见对应历史提交与 Release；本轮未重新运行的可选 Velocity 代理端到端矩阵不冒充本轮结果，见 `VERIFICATION.md` 剩余风险。