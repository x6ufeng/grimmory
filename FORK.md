# Grimmory CJK Fork (`x6ufeng/grimmory`)

本仓库基于官方 [grimmory-tools/grimmory](https://github.com/grimmory-tools/grimmory) 的最新正式发版（当前 `v3.5.1`，含热修复版本），采用轻量集成方式新增三个中文/台湾区元数据提供商：**NeoDB**、**Readmoo 讀墨** 与 **Kobo 台灣**。

## 分支模型

- `main`：与上游 `grimmory-tools/grimmory:main` 保持完全一致的镜像分支。
- `cjk-providers`：默认分支，基于上游最新正式发布标签（`vX.Y.Z`，当前 `v3.5.1`）叠加本 fork 的元数据提供商与自动化构建配置。
- 本 fork 不修改数据库表结构（无 Flyway 迁移、无独立 provider 列），因此每天自动 rebase 到上游最新正式版时几乎不会产生冲突。所有结果通过通用 `rating` 与 `externalUrl` 展示。

## 新增元数据提供商

可在 **Settings → Metadata Providers** 中按需启用：

1. **NeoDB**
   - 默认连接 `https://neodb.social`，支持自定义实例地址（`baseUrl`）与可选个人访问令牌（`accessToken`）。
   - 支持 ISBN、书名、作者搜索，以及直接粘贴 NeoDB 书籍链接（`https://neodb.social/book/<uuid>`）。
   - 评分由 NeoDB 10 分制自动换算为 Grimmory 的 5 星制。

2. **Readmoo 讀墨**
   - 直接对接 Readmoo 官方 JSON API（v2 搜索 + v3 详情 + 分期/系列接口），无需额外配置。
   - 支持 ISBN、书名、作者搜索，以及直接粘贴讀墨书籍链接（`https://readmoo.com/book/<id>`）或 15 位书籍 ID。
   - 自动提取系列名称与卷号（`seriesName` / `seriesNumber`）。

3. **Kobo 台灣**
   - 默认商店路径为 `tw/zh`（可配置）。
   - **重要限制**：Kobo 官网对服务端直接请求会返回 `403 Challenged | Kobo.com` 反爬验证页。本 fork **不绕过**任何验证；如遇到拦截，需你在浏览器登录 `kobo.com` 后，将当前会话的 `Cookie` 与一致的 `User-Agent` 填入 Kobo 设置项中。
   - 由于反爬挑战无法在离线/CI 环境实时抓取，Kobo 解析器仅基于本地合成 HTML 夹具验证，未对线上页面做实时集成验证。

## 每日自动同步配置（`FORK_SYNC_TOKEN`）

`.github/workflows/fork-sync.yml` 每天 UTC 03:00（北京时间 11:00）自动同步上游 `main` 并 rebase `cjk-providers`。由于 rebase 可能涉及 `.github/workflows/` 变更，GitHub 默认 `GITHUB_TOKEN` 无法推送工作流文件，需要手动配置一个 PAT：

1. 在 GitHub 生成一个 **Fine-grained Personal Access Token**，作用域仅限 `x6ufeng/grimmory`，授予权限：
   - **Contents**: Read and write
   - **Workflows**: Read and write
   - **Issues**: Read and write（rebase 冲突时自动提 Issue 提醒）
2. 进入仓库 **Settings → Secrets and variables → Actions → New repository secret**，添加名为 `FORK_SYNC_TOKEN` 的 Secret。

## Docker 镜像使用

构建产物推送至 GHCR（多架构 `linux/amd64`、`linux/arm64`）：

```yaml
image: ghcr.io/x6ufeng/grimmory:latest
```

同时也会推送版本标签（如 `v3.5.1-cjk`）与 `cjk` 标签。

> 注：GHCR 新包默认可能为 Private，可在 GitHub Package 设置中改为 Public，或使用 `docker login ghcr.io` 后拉取。
