# 实机日志归档说明

> **2.3.4 随机落点极速化验收（2026-12-22 00:55–01:20 +08:00）**：`SpotPoolManager.acquireReady` 空池零等待、Paper/Folia 双端并行预取候选、同区块多列并发、Folia 区域线程持票与倒计时区块卸载持票重载回检；新增 `FastSpotLookupTest` 3 项与 `DelayedRtpLandingRecheckTest` 1 项，默认套件 **235 tests / 73 个默认测试类**。JDK17/JDK21 `mvn -B clean verify` 均 235 tests / 0 failures / 0 errors / 0 skipped（`r12-jdk17-verify.log`、`r12-jdk21-verify.log`）。真实客户端矩阵 Paper 26.4 + Folia 26.3 全 PASS（`r12-server-matrix.log`、`server-matrix-20261222-005958-Paper-26.4--*`、`server-matrix-20261222-010524-Folia-26.3--*`）：首登、RTP、2 秒延迟 RTP 实测等待 Paper 11s/Folia 15s、未授权 `send` 拒绝/授权提交、admin status/reload、退服重进无重复首登、DONE=1/H2。Paper 已预生成世界关闭点池实时搜索基准（登录准备搜索 + 6 次 RTP 共 7 个样本）：P50 **229ms**、P95 1255ms，0 超时/异常/背压，6 次 RTP 客户端均同秒找到落点（`r12-live-search-benchmark-paper.log`、`server-matrix-20261222-010725-Paper-26.4--*`）。Folia 冷模板延迟 RTP 实时搜索约 11s（受现场区块生成限制，已如实记录）。CI 与 Release 的 JDK17/JDK21 gate 均运行 `mvn -B -Psecurity verify` 并 success（GitHub Actions run `50856496702` / `50856496910`），本地未另行复跑 MySQL/MariaDB、Velocity 三节点与外部领地插件集成，不冒充本轮结果。 GitHub 发布：main `2758647`、annotated tag `v2.3.4`（对象 `d07f8af87f96981daf886e76e65f759d1b1b01d2`）；CI run `50856496702` 与 Release run `50856496910` 均 success，Release id `491574420`（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.4`）；下载三资产 `sha256sum -c` 两项 OK、JAR 与本地 `target/XrWarp-2.3.4.jar` 逐字节一致并通过许可证校验；JAR SHA-256 `de6f163203b016f92d68b79d907ed856d47449c72a6d16faec51f373b2f64d26`（5,733,250 字节），source zip SHA-256 `d51dcfd9f28b8c7227cc06232e99384e9ef36bf3984072e5af9e911529242e81`（7,937,084 字节）（`verification/logs/github-actions-release-2.3.4.txt`）。

> **2.3.3 配置排版、逐项中文注释与删除全局 RTP 扣费验收（2026-12-21 22:00–23:00 +08:00）**：新增 `ConfigLayoutAndPricingTest` 4 项先失败后通过；JDK17/JDK21 `mvn -B clean verify` 均 231 tests / 0 failures / 0 errors / 0 skipped，JDK21 `-Psecurity` 231 tests、SpotBugs 0、OSV 4 依赖 0 漏洞，全新空仓库 231 tests 且 JAR 同哈希，默认套件连续 3 轮 231 tests，指定 6 类 26 tests，定向回归 52 tests，许可证通过（`r11-*`）。Paper 26.4 + Folia 26.3 无头机器人按世界首次进入矩阵全 PASS（`r11-world-first-entry-matrix.log`、`world-first-entry-20261221-223735-*`）。真实客户端全功能矩阵最终全 PASS（`r11-server-matrix.log` 与 `server-matrix-20261221-233808-{Paper-26.4,Folia-26.3}--*`）：首登随机落点、RTP 坐标变化、2 秒延迟 RTP 实测等待 Paper 10s/Folia 21s、未授权 OP `send` 拒绝、显式授权 `send` 提交、`admin status/reload`、退服重进无重复首登、正常退服与首登 DONE=1/H2 落库；早期环境失败现场 `r11-server-matrix-env-nospace-fail.log`、`r11-server-matrix-env-client-timeout-fail.log`、`r11-server-matrix-env-client-hang-fail.log` 保留但不计入通过；Velocity 代理三节点本轮未另行复跑。最终 JAR 5,730,945 字节 SHA-256 `58022812089acdd9cce726c105de1055ef14479de50a3fa8b845bce15f6c6e22`。

> **2.3.2 第十轮 `worlds.yml` 一世界一配置块、单世界 RTP 费用与全库深审验收（2026-12-21 20:30–21:20 +08:00）**：先失败证据 `r10-regression-baseline-compile-fail.log`（旧代码缺少 `XrConfig.rtpCost`）、`r10-migration-overwrite-bug-fail.log`（旧迁移错误合并 rtp.worlds/rtp.regions）、`r10-biome-precedence-bug-fail.log`（新版 first-entry 群系被旧同世界配置抢占）；修复后 `r10-migration-overwrite-bug-fix.log`、`r10-biome-precedence-bug-fix.log`。门禁：`r10-jdk17-verify.log`、`r10-jdk21-verify.log`（均 227 tests / 0 failures / 0 errors / 0 skipped）、`r10-jdk21-security-verify.log`（227 tests、SpotBugs 0、OSV 4 依赖 0 漏洞）、`r10-customrepo-jdk21.log`（全新空仓库 verify 227 tests、JAR 同哈希）、`r10-default-round1.log` / `r10-default-round2.log` / `r10-default-round3.log`（默认套件连续 3 轮）、`r10-required-targeted-tests.log`（指定 6 类 26 tests）、`r10-targeted-config-cost-tests.log`（配置/费用/迁移 27 tests）、`r10-license-verify.log`；真机 `r10-world-first-entry-matrix.log` + `world-first-entry-20261221-205947-{Paper-26.4,Folia-26.3}--*`（新版扁平配置场景 A 三世界/场景 B 首登协调全部 PASS）。最终可复现 JAR 5,736,003 字节 SHA-256 `c56ecd50f1d8d830273971651c493ce52df3de82e51bb5d4a51e3302dd5b9a5f`。说明：本轮未另行复跑真机经济插件、Velocity 代理三节点与 2s 延迟 RTP 客户端矩阵，历史证据与当前默认套件保留。

> **2.3.2 第七轮独立评审 93.0/A P1-01/P2-01 整改验收（2026-12-20 12:20–13:40 +08:00）**：基线归档 SHA-256 `5abb7506605b8865eaf507c98144657fadbc8ffe320020a7d5439a19ba4cf12a`；先失败证据 `r7-baseline-new-regressions-fail.log`（未修复代码 7 tests / 4 failures：旧出生事件被事后改写、仅 spawn+join、重复会话位置未补偿、旧 HandlerList 快照事件丢失）；修复后证据以 `r7-jdk17-verify.log`、`r7-jdk21-verify.log`（均 195 tests / 0 skipped / JaCoCo+许可证）、`r7-jdk17-security-verify.log`、`r7-jdk21-security-verify.log`（195 tests、SpotBugs 0、OSV 0 漏洞）、`r7-customrepo-jdk21.log`（全新空仓库 verify）、`r7-default-suite-3x.log`（默认套件连续 3 轮 195 tests 全绿）、`r7-targeted-six.log`（评审指定 6 类 24 tests）、`r7-targeted-after-refactor.log`（28 tests）、`r7-license.log`、`r7-permission-defaults.log`、`r7-server-matrix.log` + `server-matrix-20261220-132531-Paper-26.4--*` / `-Folia-26.3--*`（Paper 26.4 + Folia 26.3，含 2s 延迟 RTP 等待 4s/35s）、`proxy-e2e-2.3.2-r7-*`（三节点代理 `SUCCESS detail=目标服已接受传送`）、`cross-server-matrix-20261220-132835.log` + `r7-cross-server-matrix.log` 为准；首轮 Folia 冷启动搜索预算耗尽失败现场保留为 `observed-flake-r7-server-matrix.log`（重跑通过）。最终 JAR 5,685,705 字节 SHA-256 `3e2dced7f303956afefffd673b353578e93bab41169ce1855642ebf479f4c4ce`（JDK21，矩阵与代理一致）。默认测试 195 项 / 67 个测试类（另有 `RedisBusRealServerTest` 2 项由跨服矩阵运行）。详见 `VERIFICATION.md` 第 0.000000 节与 `REMEDIATION_REPORT.md` 第 0.000000 节。

> **第七轮发布记录（2026-12-20 13:40 +08:00）**：提交 `627398c762a9a585f86cfe11476efa6ef2a4a2cd`，tag `v2.3.2` 对象 `03e1a5c7c20b228d570ea7428db4d7c4fb51458f`，Release id `489741266`，main CI `50586905090`、Release Actions `50586930227` 均 completed/success；下载 JAR SHA-256 `3e2dced7f303956afefffd673b353578e93bab41169ce1855642ebf479f4c4ce`（5,685,705 字节，与本地干净 JDK21 构建一致）、source zip SHA-256 `63a41a3b76ac9505b97c5044b4d133e53e24c9ca87165b63435b5ba0332be419`（7,290,605 字节），`sha256sum -c` 与许可证校验通过。详见 `github-actions-release-2.3.2-r7.txt`。

> **2.3.2 第六轮独立评审 93.0/A P1/P2 整改验收（2026-12-19 22:40–23:40 +08:00）**：基线归档 SHA-256 `84e76996789587ff13852222a688183cfbd6ab5bcdc24a18b7b40b42a6541661`；先失败证据 `r6-baseline-new-tests-fail.log`（新 5 项 4 failures + 1 测试桩装配 error）与 `r6-baseline-p2-02-legacy-3s-fail.log`（旧 3s 期限失败）；修复后证据以 `r6-jdk17-clean-verify.log`、`r6-jdk21-clean-verify.log`（均 188 tests / 0 skipped / JaCoCo+许可证）、`r6-customrepo-jdk17.log`、`r6-security-jdk17.log`、`r6-security-jdk21.log`、`r6-acceptance-targeted-jdk17.log`（43 tests）、`r6-lifecycle-repeat.log`（JDK17×5+JDK21×3 全绿与阶段耗时）、`r6-license.log`、`r6-permission-defaults.log`、`server-matrix-20261219-232749-Paper-26.4--*` / `server-matrix-20261219-233434-Folia-26.3--*` + `server-matrix-r6-paper-final-console.log` / `server-matrix-r6-folia-final-console.log`（Paper 26.4 + Folia 26.3，含 2s 延迟 RTP）、`proxy-e2e-2.3.2-r6-*`、`cross-server-matrix-20261219-231526.log` + `cross-server-r6-console.log` 为准；最终 JAR 5,673,139 字节 SHA-256 `fcba67965c436e761651cf0fe7eefe5f94beade4d8ffeda2414c629dfb0649a8`（JDK21，矩阵与代理一致）。默认测试 188 项 / 68 个测试类。详见 `VERIFICATION.md` 第 0.00000 节与 `REMEDIATION_REPORT.md` 第 0.00000 节。

> **2.3.2 第五轮独立评审 94.0/A P1/P2 整改验收（2026-12-19 20:00–21:15 +08:00）**：基线归档 SHA-256 `f4d4bf87f781d445228ee6a8eaa1b8c2c1db7d0796a58ed4e2cca125410906d7`；本轮证据以 `baseline-2.3.2-r5-p1p2-fail.log`（13 tests / 3 failures：`DelayedRtpLandingRecheckTest` 2 + `WorldConfigSplitTest` 1）、`baseline-2.3.2-r5-p1p2-offlog.log`（源守卫先失败）、`verify-2.3.2-r5-jdk17.log`、`verify-2.3.2-r5-jdk21.log`（均 183 tests / 0 skipped）、`verify-2.3.2-r5-customrepo-jdk17.log`、`security-2.3.2-r5-jdk17.log`、`security-2.3.2-r5-jdk21.log`、`targeted-2.3.2-r5-acceptance.log`（44 tests）、`license-2.3.2-r5.log`、`permission-defaults-2.3.2-r5.log`、`server-matrix-20261219-210443-*`（Paper 26.4 + Folia 26.3，含 2s 延迟 RTP）、`proxy-e2e-2.3.2-r5-*`、`cross-server-matrix-20261219-211212.log` 为准；最终 JAR 5,653,957 字节 SHA-256 `bb7782165db9649822dbb57a6adaeeadf50877a9e8b9e1b54deaecd7a4ef0c4a`（JDK21，与矩阵/代理一致），JDK17 JAR 5,659,659 字节 SHA-256 `97ffcfaeaefd31195c267a16250d5776d44db8071acbbd97d2230538100dbffc`。新增 3 个测试类 11 项回归，默认测试 183 项 / 65 个测试类。详见 `VERIFICATION.md` 第 0.000 节与 `REMEDIATION_REPORT.md` 第 0.0000 节。 发布记录 `github-actions-release-2.3.2-r5.txt`：提交 `e629b07`、tag 对象 `5c5d1cc4…e004`、CI run `50493142435`、Release run `50493343909`、Release id `489113991`，下载 JAR SHA-256 `bb778216…0c4a` 与本地一致，`sha256sum -c` 两项 OK。

> **2.3.2 第四轮功能增强验收（2026-12-19 19:20–19:47 +08:00）**：本轮证据以 `verify-2.3.2-features-{jdk17,jdk21,custom-repo,security-jdk17,security-jdk21,license,paidrtp,targeted}.log`、`permission-defaults-2.3.2-features.log`、`server-matrix-20261219-193845-*`、`server-matrix-2.3.2-features-run.log`、`proxy-e2e-2.3.2-features-*` 为准；JDK17/JDK21 clean verify 均 172 tests / 0 skipped、BUILD SUCCESS，最终 JDK17 JAR 5,649,843 字节 SHA-256 `1a680da78c634df3502b5fc3a08b7c02324f878be88902a2ffb4d802b2467d96`。实际矩阵包含 Paper 26.4 + Folia 26.3 真实服务端与客户端 PASS（因默认提示位置改为 actionbar，测试脚本在临时配置显式切到 chat 以采集聊天日志）；代理三节点 PASS（Velocity 4.3.1 + 3×Folia 26.3 + MariaDB 10.11.20 utf8mb4 + Redis 7.2.5 + 客户端 26.3，审计 `SUCCESS detail=目标服已接受传送`，三后端错误关键词 0、关服排空 15 行）。详见 `VERIFICATION.md` 第 0.00 节。发布记录 `github-actions-release-2.3.2-features.txt`：提交 `d2aa01c`、tag 对象 `accf3c25…3ea7`、CI run `50483816905`、Release run `50483966573`、Release id `489045672`，Release JAR SHA-256 `f1e40455…9fb3`（与本地 JDK21 一致）、source zip SHA-256 `5680c4cd…6881`，`sha256sum -c` 两项 OK。

> **2.3.2 第三轮 97.0 → 100 分 P1-01 收尾验收（2026-12-18 19:20–20:03 +08:00）**：本轮证据以 `baseline-p1-01-withdraw-unknown-20261218-192656.log`（基线 3 failures）、`verify-2.3.2-p1-01-*`（JDK17/JDK21 clean verify、自定义仓库、security）、`targeted-tests-20261218-p1-01.log`（9 tests）、`license-check-2.3.2-p1-01.log`、`permission-defaults-2.3.2-p1-01.log`、`server-matrix-20261218-195429-*`、`proxy-e2e-2.3.2-p1-01-*` 为准；最终 JAR 5,606,596 字节 SHA-256 `927c07df315f64e1681d82f4d0a008ee2f50c4faf582a2c824ec07876778c220`。代理验收使用同机 MariaDB 10.11.20（MySQL 协议，显式 utf8mb4）替代无法初始化的 MySQL 8.4.7；两次环境失败现场 `proxy-e2e-2.3.2-p1-01-envfail.log`（旧数据目录 `Stale file handle`）与 `-charsetfail.log`（latin1 导致中文 `detail` 变 `?`）保留但不计入通过证据。详见 `VERIFICATION.md` 第 0.0.0 节与 `REMEDIATION_REPORT.md` 第 0.00 节。 发布记录 `github-actions-release-2.3.2-p1-01.txt`：tag 对象 `21007ebc…f96e` → `fdf67fe`，Release id `487838044`、run `50291644380`，JAR SHA-256 `927c07df…c220` 与本地一致，source zip `390fce60…5ea2`，`sha256sum -c` 两项 OK（首次 publish 因旧 Release 487836398 冲突失败，删除并重跑后 success；旧 Release 487730024 已由本轮 Release 取代）。

> **2.3.2 第二轮 92.0 → 100 分 P2/P3 收尾验收（2026-12-18 12:38–12:58 +08:00）**：本轮证据以 `verify-2.3.2-p2p3-*`、`verify-2.3.2-p2p3-customrepo-jdk17.log`、`targeted-tests-20261218-p2p3.log`、`baseline-p2p3-*`、`server-matrix-20261218-124630-*`、`proxy-e2e-2.3.2-p2p3-*`、`license-check-2.3.2-p2p3.log`、`permission-defaults-2.3.2-p2p3.log` 为准；最终 JDK21 JAR 5,604,986 字节 SHA-256 `03717f1c788aa0bc78098da8261b3c5df4c28d3d08d63ddf4230955416fa6ff9`。详见 `VERIFICATION.md` 第 0.0 节与 `REMEDIATION_REPORT.md` 第 0.0 节。下方 2.3.2 首轮发布证据（Release id `487265375`）保留为历史记录；第二轮 P2/P3 整改后已重建 `v2.3.2` tag 并重发 Release（JAR 5,604,986 字节 SHA-256 `03717f1c…6ff9`，下载 `sha256sum -c` 两项 OK），精确发布证据见 `github-actions-release-2.3.2-p2p3.txt`（Release id `487730024`，run `50276386466`，提交 `6c69187`，tag 对象 `45ae1944…a942`，source zip SHA-256 `e6dddf85…855b`）；历史提交 SHA 重写映射见 `commit-rewrite-20261218.txt`。

> **2.3.2 最终验收入口（2026-12-18）**：2.3.2 最终 JDK21 JAR SHA-256 `6271ee3044345cd81292f2c038f5e36350e30aeb669ce81a7f07e6307cbf8f03`（5,586,629 字节），JDK17 JAR SHA-256 `7d318b4fdcac64cb9d844b9796a4ce45556bde923f34c5a88d89fddfb6280263`（5,590,933 字节）。以下日志为 2.3.2 最终有效证据；下方“2.3.1 历史验证”保留已发布 2.3.1 的原始归档。
>
> - 构建与门禁：`verify-2.3.2-jdk17.log`（121 tests、JAR `7d318b4f…0263`）、`verify-2.3.2-jdk21.log`（121 tests、JAR `6271ee30…f03`）、`verify-2.3.2-offline-jdk17.log`、`verify-2.3.2-security-jdk17.log`（121 tests、SpotBugs 0、OSV 0 漏洞）、`package-2.3.2-jdk21.log`、`reproducibility-2.3.2.log`（双独立源码/仓库 JAR 字节一致）、`dependency-tree-2.3.2.log`（无 SNAPSHOT）。
> - 服务端矩阵（2.3.2 最终 JAR）：`server-matrix-20261218-090110-summary.log` 与 `-Paper-26.4--*`、`-Folia-26.3--*`、`server-matrix-2.3.2-run.log`，全部 PASS。
> - 代理 26.4（2.3.2 最终 JAR）：`proxy-e2e-264-2.3.2-{a,b,c}-server.log`、`...-velocity.log`、`...-client.log`、`...-client-chat.log`、`...-db-query.txt`、`...-summary.log`、`...-run.log`；Velocity 4.4.1 + 3 个 Paper 26.4 后端 + MySQL 8.4.7 + Redis 7.2.5 + 26.4 客户端，`xrwarp_transfers` 终态 `SUCCESS`，`player_uuid=1d95c852-ac25-3d34-aad3-6c6a9114b39f`，三后端错误关键词 0。
> - 领地插件（2.3.2 最终 JAR，Paper 26.4 + 真实客户端）：`griefprevention-final-2.3.2-{server,client-chat,summary}.log`（16.18.8，`领地=6` 拒绝，放弃后成功）、`residence-final-2.3.2-*`（6.0.4.2，无 WorldEdit/WorldGuard，`LinkageError` 修复，`领地=2` 拒绝，删除后成功）、`redprotect-final-2.3.2-*`（8.1.4，`领地=2` 拒绝，删除后成功）；三组 server.log 查询异常/ERROR/SEVERE 均 0。
> - 首次 tag 发布失败现场：`release-50199950494-test-flake.log`（Release run 50199950494 的测试夹具竞态失败摘录；同提交 CI 通过，修复测试夹具后重跑，生产 JAR 哈希不变）。
> - 2.3.2 发布记录：`github-actions-release-2.3.2.txt`：提交 `2927167`、tag 对象 `497afb4c…1c11`、CI run `50201852418`、Release run `50201872059`、Release id `487265375`；JAR 5,586,629 字节 SHA-256 `6271ee3044345cd81292f2c038f5e36350e30aeb669ce81a7f07e6307cbf8f03`、source zip 6,298,235 字节 SHA-256 `7850f30716de31edfc1a3c16823c28abdb9c4623ff84d18becf82eeda2a24660`、SHA256SUMS.txt 173 字节；下载后 `sha256sum -c` 两项 OK。2.3.2 收尾时已通过 GitHub 网页会话将加固工作流提交到 main（`05e289e`/`d665f37`），加固 CI run `50203440732` JDK17/21 实际执行 `-Psecurity` 成功；记录 `github-actions-workflows-hardening-2.3.2.txt`。
>
> 以下为 2.3.1 历史验证归档说明。

采集日期：2026-12-17 22:56 至 2026-12-18 01:14（UTC+8）。被测版本：XrWarp 2.3.1，最终代码提交 `7b016d0`（真机修复 `30e3357` + 发布门禁 SIGPIPE 修复 `7b016d0`）。本目录顶层文件为**最终整改代码/最终 JAR** 的结果：JDK 17 可复现构建 SHA-256 `2ec36d9231e96911e0ca214ccd5622f64c30d8e38b1d3874c7988248e1cd116f`（5,589,733 字节）；JDK 21 构建/Release 资产 SHA-256 `6f0729ea8136efa49065585f23e170432c4a0bf5ac3738a24245cff9823abb5d`（5,585,432 字节）。`baseline-pre-remediation/` 是整改前旧日志，不得作为最终验收输出；`observed-flake-20261217-2339-folia-*` 是首轮 Folia 实时 RTP 搜索预算耗尽失败现场（重跑通过，如实保留）。

## 构建与静态门禁（最终代码）

- `verify-2.3.1-jdk17.log`：JDK 17.0.21 `mvn -B clean verify` 完整输出：115 tests，0 failures/errors/skips，10 组 JaCoCo 门槛通过，许可证校验通过，BUILD SUCCESS；JAR SHA-256 `2ec36d…116f`。
- `verify-2.3.1-jdk21.log`：JDK 21.0.13.1 `mvn -B clean verify`：115 tests，0 skip，BUILD SUCCESS；JAR SHA-256 `6f0729…bb5d`。
- `verify-2.3.1-offline-jdk17.log`：JDK 17 `mvn -o -B clean verify`：115 tests，0 skip，BUILD SUCCESS。
- `verify-2.3.1-security-jdk17.log`：JDK 17 `mvn -B -Psecurity clean verify`：115 tests，SpotBugs `BugInstance size is 0`，OSV 4 个运行时依赖 0 漏洞，许可证通过，BUILD SUCCESS。
- `reproducibility-2.3.1.log`：两个独立 clone 源码目录 `/tmp/xr-repro-src-{c,d}` 各自使用独立本地仓库副本 `mvn -o -B -Dmaven.test.skip=true clean package`：两次 JDK17 JAR SHA-256 均为 `2ec36d…116f`（5,589,733 字节），`cmp` IDENTICAL；4 个运行时依赖 artifact 两侧哈希一致。
- `dependency-tree-2.3.1.log`：`mvn -B dependency:tree` 输出，无 SNAPSHOT。
- `targeted-tests-20261218-010500.log`：最终代码上 8 个指定测试类实际运行，共 11 tests / 0 failures / 0 errors / 0 skipped，BUILD SUCCESS。
- `regression-real-e2e-before-fix-20261218.log`：真实端到端暴露的两个缺陷的修复前回归失败证据（`RedisBusRealServerTest.idleSubscriberKeepsReceivingPastConfiguredReadTimeout` 与 `TransferRepositoryTest` 迟到的 `SENT` 降级 `SUCCESS`，2 failures / 3 tests）。
- `regression-real-e2e-after-fix-20261218.log`：修复后同组回归通过（4 tests / 0 failures，`TransferRepositoryTest` 7 项断言全过）。

## 跨服三节点与 Redis（最终代码 + 真实 Redis 7.2.5）

- `cross-server-matrix-20261218-005617.log`：`bash verification/run-cross-server-matrix.sh` 完整输出：三节点受控 RESP2 Redis A—B—C 协议证据行（`A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS … early_result=deferred duplicate=settled-once nonholder=rejected timeout=once`）、弱密钥 4 例 fail-closed、强密钥 HMAC-SHA256/无明文/伪造/错误密钥/过期/重放/常量时间证据行；`CrossServerThreeNodeTest` 1 项、`RedisAuthHardeningTest` 2 项、真实 Redis 上 `RedisBusRealServerTest` 2 项（回环 + 空闲超读超时保活）全部 PASS。
- `cross-server-matrix-20261217-225613.log`：首轮矩阵历史证据（保留，不含后加的保活回归测试）。

## Paper 26.4 与 Folia 26.3 真实服务端矩阵（最终 JAR）

- `server-matrix-20261218-003615-summary.log` 与对应 `-Paper-26.4--*`、`-Folia-26.3--*`：最终 JDK21 JAR（SHA-256 `6f0729…`）的 Paper 26.4 / Folia 26.3 真实客户端矩阵全部 PASS（首登、RTP、权限拒绝/显式授权 send、admin status/reload、重进、正常关服、DONE=1）；两份 server.log 的 `ERROR|SEVERE|ThreadAccess|Redis 连接断开` grep 计数为 0。测试使用测试权限桥 `verification/matrix-test-plugin/MatrixGrant.jar`（不进发布 JAR）。
- `server-matrix-20261217-230204-*`、`server-matrix-20261217-234056-*`：首轮整改 JAR（JDK17 与旧 Release）矩阵证据，保留作历史记录。
- `observed-flake-20261217-2339-folia-{server,client}.log`：旧 Release JAR 首轮矩阵在全新 Folia 世界执行 `/xrwarp rtp` 时 24 秒搜索预算耗尽，客户端提示“未找到安全落点”；无 ThreadAccess/ERROR/Exception，随后重跑通过，作为剩余风险原始证据保留。

## 真实存储后端（最终 JAR）

- `mariadb-final-2.3.1-{server,client,run}.log` 与 `mariadb-final-2.3.1-db-query.txt`：Paper 26.4-53 + 最终 JAR 连接 MariaDB 10.11.20 `127.0.0.1:3307/xrwarp_live`；真实客户端收到首登提示，`xrwarp_first_join` 实查 `DONE` 记录（`ddc7a8f1-0666-3e8b-88a3-35a3f411055b world -12.5,-60,-32.5 revision=2`）；server.log 错误关键词 0 命中。
- `mysql-final-2.3.1-{server,client,run}.log` 与 `mysql-final-2.3.1-db-query.txt`：Paper 26.4-53 + 最终 JAR 连接 MySQL 8.4.7 `127.0.0.1:3308/xrwarp_live`；真实客户端收到首登提示，`xrwarp_first_join` 实查 `DONE` 记录（`61c9f25b-90af-39e5-8f02-f99e515992e6 world 378.5,-60,-424.5 revision=2`），自动建表 DDL 含 utf8mb4 与 `revision DEFAULT 1`；server.log 错误关键词 0 命中。注意复跑脚本不清库，需先清空 `xrwarp_first_join`。

## 真实领地插件（最终 JAR，Paper 26.4-53）

- `lands-final-2.3.1-{server,client-chat,summary}.log`：Lands 9.3.0，`lands 可用=true`；领前 RTP 成功 `(9,6)`，`/lands create TestLand` 后 `候选…领地=20` 拒绝（客户端提示未找到安全落点）。
- `towny-final-2.3.1-{server,client-chat,summary}.log`：Towny 0.103.2.0，`towny 可用=true`；领前 RTP 成功 `(5,10)`，`/town new TestTown` 后 `候选…领地=17` 拒绝。
- `worldguard-final-2.3.1-{server,client-chat,summary}.log`：WorldGuard 7.0.22，`worldguard 可用=true`；定义 `block-all` 区域后 `候选…领地=20` 拒绝，`/region remove block-all` 后 RTP 成功 `(15,-5)`。
- 上述领地 server.log 保留测试环境上游/第三方插件错误（flat 世界 `No key layers in MapLike[{}]`、Paper 26.4 旧插件环境 OP 命令树 `ClientboundCommandsPacket` 的 `UnsupportedOperationException`、旧 eco/libreforge/EcoEnchants/PlaceholderAPI 加载失败），不属于 XrWarp 异常；XrWarp provider 检测、领地拒绝与放行证据均已在对应 summary/client-chat 中记录。

## 真实代理三节点端到端（最终 JAR）

- `proxy-e2e-2.3.1-{a,b,c}-server.log`、`proxy-e2e-2.3.1-velocity.log`、`proxy-e2e-2.3.1-client-chat.log`、`proxy-e2e-2.3.1-db-query.txt`、`proxy-e2e-2.3.1-summary.log`：Velocity 4.3.1（协议上限 26.3）+ 3 个 Folia 26.3 后端 a/b/c + MySQL 8.4.7 `xrwarp_proxy` + Redis 7.2.5 + 真实 Minecraft 26.3 客户端 `PROXYF84B`。玩家登录 b，a 控制台 `xrwarp send PROXYF84B c` 后 b 离开、c 加入，A 收到一次“已把 PROXYF84B 提交传送到 c”，Velocity 记录 b/c 连接切换；MySQL `xrwarp_transfers` 最终 `transfer_state=SUCCESS`、`detail=目标服已接受传送`、`player_uuid=6a8802cd-4587-3b93-920f-cf1cad7bba11`。三后端 server.log 的 `ERROR|SEVERE|ThreadAccess|Redis 连接断开` 均 0 命中。复跑脚本为 `verification/run-proxy-e2e.sh`。

## 首轮整改与发布历史证据（保留）


- `github-actions-release-20261217.txt`：首轮提交 `6e72d6c` 的 CI run 50090261405、Release run 50090270246、旧 Release id 486605173、旧三资产（JAR SHA-256 `605c1cdf…7749`、source zip `f98ef140…8457`）与下载校验记录（历史保留）。
- `github-actions-release-20261218.txt`：最终提交 `7b016d0` 的 CI run 50110745485（JDK17/21 success）、Release run 50110763627（success）、Release id 486741870、三资产大小/SHA-256（JAR `6f0729…bb5d` 5,585,432 字节、source zip `2f5182d0…0511` 6,181,992 字节、SHA256SUMS `2c88b8eb…0bf0fe` 173 字节）、下载后 `sha256sum -c` 两项 OK、JAR/source zip 检查与失败中间运行 50110265565 的修复说明。
- `mariadb-final-2.3.1-*` 已由本轮最终 JAR 复验结果覆盖；`server-matrix-20261217-*` 等首轮矩阵证据保留作历史记录（最终验收以 `server-matrix-20261218-003615-*` 为准）。

## 整改前历史基线（`baseline-pre-remediation/`，不作为最终结果）

由整改前 `README` 引用的旧日志整体移入该子目录，采集于 2026-12-17 14:18–15:28 +08:00（被测旧 JAR SHA-256 `2d799f…4070`，6,841,229 字节，早于本轮 P0 代码整改）：

- `mysql-2.3.1-*`、`maria-2.3.1-*`、`mysql-mariadb-2.3.1-db-query.txt`：旧版 MySQL 8.4.7（3308）与 MariaDB 10.11.5（3307）首登/send/JSON 字段历史证据。
- `lands-2.3.1-*`、`towny-2.3.1-*`、`worldguard-2.3.1-*`：旧版 Paper 26.4 上 Lands 9.3.0、Towny 0.103.2.0、WorldGuard 7.0.22 真实客户端领地拒绝/放行历史证据。
- `paper26.4-2.3.1-*`、`folia26.3-2.3.1-*`、`load-paper26.4-2.3.1-*`：旧版 Paper/Folia 基线日志与 10 分钟高负载压测（120 采样点）。

脱敏说明：顶层服务端矩阵日志中临时测试服端口随机，玩家名为测试生成的短名；未包含密码、令牌或外部地址。旧日志中的 `<loopback>` 等脱敏标记保持原样。最终验证命令与未验证边界见根目录 `VERIFICATION.md`。

## 按世界首次进入（first-entry）与第八轮功能验收（2026-12-21）

- `world-first-entry-20261221-004819-{Paper-26.4,Folia-26.3}--{A,B}-*`：`verification/run-world-first-entry-matrix.sh` 无头机器人真实服务端矩阵（Paper 26.4 / Folia 26.3）。场景 A 三世界各自首次进入一次、回主世界/再回下界/退服重进不重复、H2 `world_visits` 三行 DONE/0 PENDING 且坐标与机器人实际落点一致；场景 B 全服首登一次、`first_join` 与 `world_visits` 坐标一致。`r8-world-first-entry-matrix.log` 为脚本完整 stdout。
- `r8-jdk17-verify.log`、`r8-jdk21-verify.log`：JDK17/JDK21 `mvn -B clean verify`，均 217 tests / 0 failures / 0 errors / 0 skipped / BUILD SUCCESS。
- `r8-jdk21-security-verify.log`：JDK21 `mvn -B -Psecurity verify`，217 tests、SpotBugs 0、OSV 4 依赖 0 漏洞、许可证通过；首轮 OSV 外部 503 失败关闭记录未计通过，重试成功。
- `r8-default-round2.log`、`r8-default-round3.log`：默认套件 JDK21 连续重复轮次（与 `r8-jdk21-verify.log` 合计 3 轮全绿）。
- `r8-license.log`：`verification/verify-license.sh target/XrWarp-2.3.2.jar` 退出 0；`r8-world-first-entry-unit.log`：首次进入定向 21 tests（含 Folia 丢任务自愈回归）全绿。
- `github-actions-release-2.3.2-first-entry.txt`：提交 `dd24023` 的最终发布记录（tag `v2.3.2`、Release id `490222564`、CI run `50653841846`、Release run `50653867420`、三资产大小与 SHA-256、下载 `sha256sum -c` 两项 OK）；`r8-license-final-release.log`：下载后的 Release JAR 许可证校验退出 0。
- 已清理本功能开发过程中产生的失败/过期矩阵目录（003247 等）；仅保留最终修复后一次完整 PASS 的 004819 证据。Folia 区域转移静默丢任务缺陷及其修复详见 `VERIFICATION.md` 第 0.0000000 节与 `REMEDIATION_REPORT.md`。

## 第二轮深审（Folia 阶段级丢任务自愈与首入可靠性加固，2026-12-21）

- `world-first-entry-20261221-014010-{Paper-26.4,Folia-26.3}--{A,B}-*`：最终干净 JDK21 JAR 上无头机器人真实矩阵，Paper 26.4 + Folia 26.3 场景 A（三世界各一次、回访/退服重进不重复、H2 三行 DONE/0 PENDING、坐标一致）与场景 B（全服首登按 join 圆环 1000..7000、仅一次、first_join 与 world_visits 一致）全 PASS；`r9-world-first-entry-matrix.log` 为完整 stdout。旧 `004819` 为上一轮历史 PASS 证据保留。
- `r9-jdk17-verify.log`、`r9-jdk21-verify.log`：JDK17/JDK21 `mvn -B clean verify`，均 220 tests / 0 failures / 0 errors / 0 skipped / BUILD SUCCESS。
- `r9-jdk21-security-verify.log`：JDK21 `mvn -B -Psecurity clean verify`，220 tests、`BugInstance size is 0`、OSV 4 个运行时依赖 0 漏洞、许可证通过。
- `r9-default-round2.log`、`r9-default-round3.log`：JDK21 默认套件连续重复轮次（与 `r9-jdk21-verify.log` 合计 3 轮全绿）。
- `r9-world-first-entry-unit.log`：定向 31 tests 全绿（WorldFirstEntryServiceTest 17 含 3 项新回归、WorldVisitStoreTest 5、WorldFirstEntryConfigTest 2、NewMechanicsTest 5、ArchitectureGuardTest 2）。
- `r9-license.log`：`verify-license.sh target/XrWarp-2.3.2.jar` 退出 0；`r9-final-sha.txt`：最终 JAR SHA-256 `fc23bf4d5bb532d2dd8cb06a8cd917543eff0ba937bd208051ec31f280c8a727`。
- 失败/调试中间日志（012943 部分环节、013632 单 Paper 调试）已删除，不计入最终验收。
