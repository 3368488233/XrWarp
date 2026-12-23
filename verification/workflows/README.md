# GitHub Actions 工作流副本与说明

本目录保存 `.github/workflows/ci.yml` 与 `.github/workflows/release.yml` 的当前副本，修改后须保持与 `.github/workflows/` 逐字节一致：

```bash
cmp verification/workflows/ci.yml .github/workflows/ci.yml
cmp verification/workflows/release.yml .github/workflows/release.yml
```

## 当前 r17 版本（2026-12-23）

由于本机 token 仅含 `repo` scope（缺少 `workflow` scope），`.github/workflows/*.yml` 的更新继续通过用户已登录的 GitHub 网页会话原样上传到 main；本目录副本与本地/远程 `.github/workflows/` 保持一致。

- `ci.yml`（SHA-256 `b6f339f4a3922bc9b1e51c07ea9ee826a954b192021f357b1a484b44f161578f`）：在原有 JDK17/21 × Maven wrapper-3.9.16/system-3.10.0 Verify & Security、真实 Paper 26.4/Folia 26.3 `server-matrix`、真实 Redis `cross-server-matrix` 基础上，新增：
  - `mcdata-repro`：`bash verification/build-mcdata.sh` 从固定 SHA-512 上游包与仓库补丁重建协议归档，`sha256sum -c verification/mcdata/SHA256SUMS`，`git diff --exit-code -- verification/mcdata`；
  - `storage-smoke`：`mysql:8.4`（端口 3306）与 `mariadb:11.4`（端口 3307）服务容器，`MVN=./mvnw XRS_STORAGE_SMOKE_LOG=/tmp/storage-smoke.log bash verification/run-ci-storage-smoke.sh`，上传 `storage-smoke-logs` artifact；
  - `claim-matrix`：JDK 25 + 固定版本 `mineflayer@4.39.0`/`minecraft-protocol@1.68.0`/`minecraft-data@3.119.0`/`prismarine-chunk@1.41.0`/`prismarine-physics@1.11.1`，`./mvnw -B -DskipTests package` 后运行 `bash verification/run-ci-claim-matrix.sh`（真实 Paper 26.4-71 + WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01），上传 `claim-matrix-logs` artifact；
  - 顶层 `permissions: contents: read`，全部 Action 固定 40 位 commit SHA。
- `release.yml`（SHA-256 `e1588d111eb5e0c307b6939094e25a1267f76787f67ae0c7da279b18af489ee6`）：保留 JDK17/21 `gate`、真实服务端与跨服门禁，新增同名 `mcdata-repro`、`storage-smoke`、`claim-matrix` 强制门禁（artifact 加 `release-` 前缀），并将 `publish.needs` 扩展为 `[gate, server-matrix, cross-server-matrix, mcdata-repro, storage-smoke, claim-matrix]`，任一失败阻断发布；顶层只读、写权限仅限 `publish`，打包含 `verify-license.sh` 校验与 tag/pom 版本一致性检查。

本轮 workflow 经已登录 GitHub 网页会话提交：`d53692e`（`ci.yml`）、`37efde1`（`release.yml`），远程文件与本目录副本 SHA-256 逐字节一致。GitHub Actions 真实 CI run `51301889176`（`main @ 37efde1`）completed/success，9 个作业全部 success，12 个 artifact；完整记录见 `../logs/r17-github-actions-ci.txt`。

## 历史加固记录（2.3.2 r16 及之前）

- 2.3.2 首次加固提交：`release.yml` 提交 `05e289e`（SHA-256 `a90ccf762c41dc49825c25d000dbb5691a9b4bdd3024716f0b9b9ab2df943316`），`ci.yml` 提交 `d665f37`（SHA-256 `fd130fab31d461546f7982ab7412deb80df67d3d50ee715f2d2c4bcbb3bbbc71`）；CI run `50203440732` success（JDK17/21 job 均执行 `mvn -B -Psecurity verify` 并 success）。
- r15/r16 期间继续通过 GitHub 网页会话落地 `server-matrix` / `cross-server-matrix` 作业与 JDK17/21 × wrapper/system 四矩阵；GitHub Actions CI run `51280388812`（r16 `e97187a`）六作业全部 success，详见 `../logs/r16-github-actions-ci.txt`。

## 后续更新

本机 token 文件仍只有 `repo` scope；若未来再用 git 推送 `.github/workflows/*` 修改，应使用含 `workflow` scope 的凭证或继续通过已登录 GitHub 网页会话编辑并随后执行：

```bash
git fetch origin && git pull --rebase origin main
cmp verification/workflows/ci.yml .github/workflows/ci.yml
cmp verification/workflows/release.yml .github/workflows/release.yml
```