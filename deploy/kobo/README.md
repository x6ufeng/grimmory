# Grimmory × Kobo Store 元数据 provider

给 Grimmory（Booklore 的社区后继版）加一个 **Kobo Store** 元数据来源，打包成 docker compose 自建部署。

- 基线版本：见 [`UPSTREAM_BASE`](UPSTREAM_BASE)（建分支时是 Grimmory **v3.5.1**，2026-11-20 的正式版，commit `dfbf756`）。上游发新 release 后，fork 默认分支上的 `.github/workflows/fork-sync.yml` 每天自动把 Kobo 提交 rebase 到新 tag、跑测试、推送本分支并发布镜像。
- 本分支 `kobo-metadata-provider` = 上游 release tag + Kobo 提交（10 个文件：后端新增 `KoboParser` + 单元/在线测试，前端设置页加开关和商店选择）+ 本目录的部署文件
- 不改数据库结构，没有 Flyway 迁移。以后换回官方镜像不会留下数据库问题，只是设置里的 Kobo 开关会失效。

## 为什么官方版拿不到 Kobo 元数据

1. 官方 Grimmory v3.5.1（以及 develop 分支）**没有 Kobo 元数据 provider**，内置的只有 OpenLibrary、Amazon、Goodreads、Google、Hardcover、Comicvine、Douban、Lubimyczytac、RanobeDB、Audible 和 Apple Books。
2. 以前有人给 Booklore 提过 Kobo provider（booklore-app/booklore PR #2134），维护者测试时 kobo.com 一直返回 403，PR 最后被关掉了。
3. 我实测（2026-11-30，机房 IP）：kobo.com 前面有 Cloudflare bot 防护，**按 TLS/HTTP2 指纹拦截**。
   - Java `HttpClient`、curl/OpenSSL、cloudscraper 都返回 `403 Challenged | Kobo.com`，换 User-Agent 也没用。
   - 用 curl_cffi 模拟 **Safari** 的 TLS 指纹就能 200。模拟 Chrome 反而被拦。
   - 所以光改 Java 代码绕不过去。这里加了一个很小的 **kobo-fetcher** 边车容器（Python + curl_cffi），专门替 Grimmory 抓 kobo.com 页面。

## 组成

| 服务 | 作用 |
|---|---|
| `grimmory` | 用仓库根目录的官方 Dockerfile 从本分支源码编译（与官方镜像构建方式完全相同） |
| `kobo-fetcher` | 只允许请求 `https://www.kobo.com/…`，不是开放代理；不映射端口到宿主机；每次请求至少间隔 1 秒，成功结果缓存 15 分钟；支持 `KOBO_PROXY` |
| `mariadb` | 和官方 compose 一样 |

## Kobo provider 抓什么

- **ISBN 搜索**：`/{国家}/{语言}/search?query=<ISBN>` 会直接跳到书页，解析整页。
- **书名 + 作者搜索**：读搜索页里 Next.js 的 `__NEXT_DATA__` JSON，最多 10 条结果。前 3 条（自动刷新时只取第 1 条）再打开书页，补全完整简介、分类和页数。没结果时会改用只搜书名再试一次。
- **两种书页版式都支持**：
  - 旧版：美区、台区（schema.org Book JSON + HTML）
  - 新版：日区，Next.js RSC 数据
- **字段**：书名、副标题、作者（只取 Author 角色，不含译者和插画）、出版社、出版日期、简介（HTML，已清理）、系列名和集数、ISBN-13、语言、分类、页数（有就填），还有封面。
  - 封面取 `cdn.kobo.com` 的原图，去掉尺寸参数。
  - ISBN 只认 978/979 开头的。日区很多书只有 Kobo 内部编号（例如 431…），这种不会填进 ISBN。
  - Kobo 书页链接写进 `externalUrl`。
- **不抓**评分。Grimmory 没有放 Kobo 评分的字段，加字段就得改数据库。

## 部署方式 A：用预构建镜像（不用在服务器上编译）

GitHub Actions 发布到 `ghcr.io/x6ufeng/grimmory-kobo:<版本>` / `:latest` 和 `ghcr.io/x6ufeng/kobo-fetcher:latest`。

```bash
git clone -b kobo-metadata-provider --depth 1 https://github.com/x6ufeng/grimmory.git
cd grimmory/deploy/kobo
cp .env.example .env && nano .env
docker compose pull grimmory kobo-fetcher
docker compose up -d --no-build
```

想一直用最新版：在 `.env` 里设 `GRIMMORY_IMAGE=ghcr.io/x6ufeng/grimmory-kobo:latest`，以后 `docker compose pull && docker compose up -d --no-build`。

## 部署方式 B：在你的服务器上编译

```bash
# 1. 拉取这个分支
git clone -b kobo-metadata-provider --depth 1 https://github.com/x6ufeng/grimmory.git
cd grimmory/deploy/kobo

# 2. 配置
cp .env.example .env
nano .env          # 改 DB_PASSWORD / DB_ROOT_PASSWORD；需要代理就填 KOBO_PROXY

# 3. 编译并启动（用仓库根目录的官方 Dockerfile 从本地源码构建；第一次 5–15 分钟，建议 ≥4 GB 内存）
docker compose up -d --build
docker compose logs -f grimmory   # 看到 Started BookloreApplication 即成功

# 4. 测试边车能否访问 Kobo
docker compose exec kobo-fetcher python -c "import urllib.request;r=urllib.request.urlopen('http://127.0.0.1:8191/fetch?url=https%3A%2F%2Fwww.kobo.com%2Ftw%2Fzh%2Fsearch%3Fquery%3D9789862626078');print(r.status, r.headers['X-Final-Url'])"
# 期望：200 https://www.kobo.com/tw/zh/ebook/6V6enlGBaTWMZp1HO2wKLA?...
```

需要 Docker Compose v2 + buildx ≥ 0.17。数据目录（`data/ books/ bookdrop/ config/`）默认建在 `deploy/kobo/` 下，已在 `.gitignore` 里；想放别处就改 `docker-compose.yml` 的 volumes。

### 已经在跑官方 Grimmory 的话
- 保留原来的 `./data`、`./books`、`./bookdrop`、`./config`（MariaDB）目录和数据库名/用户/密码，把 volumes 路径指向它们即可。
- 先备份 `data` 和 `config`。本分支不改数据库结构。

### 国内网络
- **编译时**要访问 Docker Hub（node、gradle、eclipse-temurin、static-ffmpeg 基础镜像）、npm、Maven Central，以及 kepubify 的 GitHub release；国内请给 Docker daemon/构建配代理或镜像源。
- **运行时**只有 kobo-fetcher 访问 kobo.com；连不上/被 403 就在 `.env` 设 `KOBO_PROXY=http://<代理IP>:<端口>`（也支持 `socks5h://`），然后 `docker compose up -d kobo-fetcher`。
- 封面图由 Grimmory 直接从 `cdn.kobo.com` 下载（不走边车）。

## 启用 provider

1. 登录 Grimmory → **设置 → 元数据（Metadata）→ Metadata Providers**。
2. 在「Providers with Configuration」里打开 **Kobo Store**，在 Region 里选商店：
   - `台灣 Taiwan (中文)` = `tw/zh`，适合繁中书
   - `日本 Japan (日本語)` = `jp/ja`
   - `United States (English)` = `us/en`
   - 还有港、新、加、英、澳、德、法、意、西、荷、巴西
3. 点 **Save Configurations**。
4. 单本书：打开书 → 元数据 → 搜索。provider 列表里会出现 Kobo。
5. 批量刷新：在「高级获取选项」里，可以把各字段的 P1–P4 优先级设成 `Kobo`。

一次只能选一个商店。简中书在 Kobo 上很少，台区搜简体书名一般也能搜到繁体版。

## 更新 / 升级

- 官方出新版时，fork 的 Actions 每天自动 rebase 本分支（是强制推送）。所以本地更新要用：`git fetch origin && git reset --hard origin/kobo-metadata-provider`，然后 `docker compose up -d --build`（方式 B），或者 `docker compose pull && docker compose up -d --no-build`（方式 A）。
- 自动 rebase 冲突或测试失败时，本分支保持不动，Actions 运行会标红（GitHub 会发邮件通知）。fork 开了 Issues 的话还会自动开一个 issue。
- 只更新边车：`docker compose build --pull kobo-fetcher && docker compose up -d kobo-fetcher`。
- 若 Kobo 更新了 Cloudflare 规则导致 Safari 指纹也被拦：试 `KOBO_IMPERSONATE=safari_ios,safari18_0,chrome`，或升级 curl_cffi（改 `kobo-fetcher/Dockerfile` 里的版本号）。
- 回到官方版：把 `build:` 换回 `image: ghcr.io/grimmory-tools/grimmory:<版本>`，数据库无影响。

## 排错

- **搜不到结果**：`docker compose logs grimmory | grep Kobo`
  - 出现 `answered 403 (Cloudflare challenge)` 说明 IP 或指纹被拦了，配 `KOBO_PROXY` 或换出口。
  - 出现 `failed to parse` 说明 Kobo 改了页面结构，需要更新解析代码。
- **看边车日志**：`docker compose logs kobo-fetcher`，响应头 `X-Impersonate` 是这次用的指纹，`X-Kobo-Challenged: 1` 表示被拦了。
- **本地跑解析器测试**（需要 JDK 25）：
  ```bash
  cd grimmory/backend
  KOBO_LIVE_TEST=1 KOBO_FETCHER_URL=http://localhost:8191 ./gradlew test --tests '*KoboParserTest*'
  ```

## 注意

- 这是抓取 kobo.com 公开网页的非官方做法，可能违反 Kobo 的使用条款，Kobo 也随时可能改版或加强拦截。请只用于自己的书库，别大批量刷。边车默认每秒最多 1 个请求。
- 本分支没有提交到上游，也不是官方功能。
