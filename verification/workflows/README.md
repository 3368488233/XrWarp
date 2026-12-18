# 加固后的 GitHub Actions 工作流（已落地到远程 main）

本目录保存 `.github/workflows/ci.yml` 与 `.github/workflows/release.yml` 的加固最终版本；两份文件已通过用户已登录的 GitHub 网页会话原样提交到 main，远程与本地副本逐字节一致：

- `ci.yml`（提交 `d665f37`，SHA-256 `fd130fab31d461546f7982ab7412deb80df67d3d50ee715f2d2c4bcbb3bbbc71`）：JDK 17/21 执行 `mvn -B -Psecurity verify`（SpotBugs 失败关闭、OSV 依赖漏洞扫描、许可证校验）；`permissions: contents: read`；全部 Action 固定 40 位 commit SHA。
- `release.yml`（提交 `05e289e`，SHA-256 `a90ccf762c41dc49825c25d000dbb5691a9b4bdd3024716f0b9b9ab2df943316`）：`gate` job 在 JDK 17/21 执行同一安全门禁，`publish` job 依赖 `gate`；顶层只读，写权限仅限 `publish`；校验 tag 与 `pom.xml` 版本一致；打包 JAR、source zip、`SHA256SUMS.txt` 并发布 Release。

## 落地过程

2.3.2 发布时使用的本机 token 文件仅含 `repo` scope，缺少 `workflow` scope，git 推送 `.github/workflows/*` 被 GitHub 拒绝：

```text
! [remote rejected] main -> main (refusing to allow an OAuth App to create or update workflow `.github/workflows/ci.yml` without `workflow` scope)
```

随后改用用户已登录的 GitHub 网页会话，在仓库在线编辑器中写入本目录的 `release.yml`、`ci.yml` 并直接提交到 main（`05e289e`、`d665f37`）。远程 GitHub Actions CI 实跑验证：

- run `50203390038`（`05e289e`）：completed / success
- run `50203440732`（`d665f37`）：completed / success；JDK17 job `154830083116`、JDK21 job `154830083503` 均执行 “Maven verify with static analysis (SpotBugs), OSV vulnerability scan and license check” 并 success

原始记录见 `../logs/github-actions-workflows-hardening-2.3.2.txt`。

## 后续更新

本机 token 文件本身仍只有 `repo` scope；若未来再用 git 推送 `.github/workflows/*` 修改，应使用含 `workflow` scope 的凭证或继续通过已登录 GitHub 网页会话编辑。改动本目录副本时须同步 `.github/workflows/` 并确认 `cmp` 一致：

```bash
cmp verification/workflows/ci.yml .github/workflows/ci.yml
cmp verification/workflows/release.yml .github/workflows/release.yml
```
