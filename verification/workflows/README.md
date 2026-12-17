# 加固后的 GitHub Actions 工作流（待有 workflow 权限的凭证推送）

本目录保存本轮整改完成的 `.github/workflows/ci.yml` 与 `.github/workflows/release.yml` 最终版本：

- `ci.yml`：JDK 17/21 执行 `mvn -B -Psecurity verify`（SpotBugs 失败关闭、OSV 依赖漏洞扫描、许可证校验）；`permissions: contents: read`；全部 Action 固定 40 位 commit SHA。
- `release.yml`：`gate` job 在 JDK 17/21 执行同一安全门禁，`publish` job 依赖 `gate`；写权限仅限 `publish`；校验 tag 与 `pom.xml` 版本一致；打包 JAR、source zip、`SHA256SUMS.txt` 并发布 Release。

## 为什么没有直接写入 `.github/workflows/`

本轮使用的 GitHub 凭证为仅含 `repo` scope 的经典 OAuth token（`x-oauth-scopes: repo`），缺少 `workflow` scope。推送修改 `.github/workflows/*` 的提交时 GitHub 拒绝：

```text
! [remote rejected] main -> main (refusing to allow an OAuth App to create or update workflow `.github/workflows/ci.yml` without `workflow` scope)
```

GitHub Contents API 更新工作流同样返回 `404 Not Found`。因此远程 `.github/workflows/` 暂时保持整改前版本，以免阻塞其余代码、测试、文档与发布；本目录文件是完整可用版本。

## 应用方式

使用具备 `workflow` scope 的 token 或仓库管理员在网页端执行：

```bash
cp verification/workflows/ci.yml .github/workflows/ci.yml
cp verification/workflows/release.yml .github/workflows/release.yml
git add .github/workflows
git commit -m "ci: 启用安全门禁并固定 Action SHA"
git push origin main
```

应用后运行 `rg -n "uses: .*@[0-9a-f]{40}" .github/workflows` 应覆盖全部 Action，并在 Actions 页面确认 JDK 17/21 的 `mvn -B -Psecurity verify` 均成功。
