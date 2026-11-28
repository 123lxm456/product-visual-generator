# 商品视觉图生成系统（Java）

Java 21 / Spring Boot 3.5.16 单模块后端。上传商品图，按珠宝、箱包、行李箱、鞋、帽、玩具及其他非服装商品策略生成五张展示图、中文商品长图和六图 ZIP，提供微信登录、充值计费、任务恢复、个人中心及管理后台。

旧 Python、Shell、PHP 运行体系及依赖已移除。

## 快速运行

需要 **JDK 21**。Maven Wrapper 固定 Maven 3.9.11 并校验分发包 SHA-256；首次构建需要访问 Maven Central。

```powershell
# Windows：先安装 JDK 21，将 JAVA_HOME 配置为实际安装路径
# 示例：$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
.\mvnw.cmd verify
& "$env:JAVA_HOME/bin/java.exe" -jar target/product-visual-generator-1.0.0.jar
```

```bash
# Linux / macOS：JAVA_HOME 指向 JDK 21
sh mvnw verify
java -jar target/product-visual-generator-1.0.0.jar
```

打开 `http://127.0.0.1:8080`，选择开发环境登录。默认 H2 文件数据库 `var/visual.mv.db`，产物保存在 `outputs/java`。默认开启 **DEMO**，只进行本地图像排版，不理解商品、不请求 AI、不收取费用，图片明确包含 DEMO 标识。工作台、个人中心及充值入口沿用原页面。管理入口 `/admin/login`，仅本地开发默认 `admin / dev-admin-change-me`。

本地 CLI 复用同一任务与产物流程：

```bash
java -jar target/product-visual-generator-1.0.0.jar --spring.main.web-application-type=none --app.cli-input=src/test/resources/fixtures/product.jpg
# 可增加 --app.cli-detail=detail.jpg --app.cli-style=style.jpg（风格参考仅用于珠宝）
```

CLI 完成后关闭应用，日志输出实际产物目录。上传、分析和生成均由 Java 完成。

## 配置与部署

Java **不自动读取 `.env`**。`.env.example` 给出完整生产变量示例，应通过环境变量、外部 application 配置或部署平台注入。原 `.env`、`cert/`、`var/app.db` 和原 `outputs/` 作为已有业务数据保留，不加入 Git；不要将这些目录暴露为静态资源。

生产启动：

```bash
java -jar target/product-visual-generator-1.0.0.jar --spring.profiles.active=prod
```

生产 profile 强制真实 AI、MySQL、Secure Cookie，启动时核验 HTTPS 公网地址、微信登录参数、模型密钥、管理员 BCrypt 哈希、下载签名密钥及支付商户关键参数。MySQL 建议 8.4；先创建空数据库和专用用户，Flyway 自动建表，HikariCP 管理连接池。`prod` 参数缺失时应启动失败，而不是退回模拟服务。

核心配置：

| 变量 | 用途 |
| --- | --- |
| `DB_URL / DB_USER / DB_PASSWORD` | MySQL JDBC URL 及凭据 |
| `QWEN_BASE_URL / QWEN_API_KEY / QWEN_MODEL` | 兼容 OpenAI 的视觉分析与一致性检查 |
| `IMAGE2_BASE_URL / IMAGE2_API_KEY / IMAGE2_MODEL` | 支持 multipart images/edits、返回 b64_json 的图片编辑服务 |
| `AI_MOCK / APP_DEVELOPMENT / PAYMENT_REQUIRED` | 真实模型、开发登录及是否预留/扣减次数；prod profile 已固定安全值 |
| `JOB_WORKERS / JOB_QUEUE_CAPACITY / JOB_USER_LIMIT` | 本实例并行任务数、排队容量、个人进行中任务上限 |
| `AI_PARALLELISM / JOB_TIMEOUT_SECONDS` | 本实例模型请求并发上限、任务总超时 |
| `APP_PUBLIC_URL / WECHAT_APP_ID / WECHAT_APP_SECRET` | HTTPS 域名与公众号登录；回调为 `/api/auth/wechat/callback` |
| `ADMIN_PASSWORD_HASH / DOWNLOAD_TRANSFER_SECRET` | BCrypt 管理员密码与至少32字符下载签名密钥 |
| `WX_MCH_ID / WX_MCH_SERIAL_NO / WX_API_V3_KEY` | 微信商户参数；API v3 key 必须32字节 |
| `WX_PRIVATE_KEY_PATH / WX_PLATFORM_PUBLIC_KEY_PATH / WX_PLATFORM_PUBLIC_KEY_ID` | PKCS#8 商户私钥、平台公钥及其 ID；通知地址为 `/api/payment/notify` |

BCrypt 哈希应由可信密码工具生成。容器示例：复制 `.env.example` 为 `.env.java` 并填入真实配置，再运行 `docker compose --env-file .env.java up --build -d`。Compose 文件中的 BCrypt `$` 字符需按注释转义。Dockerfile 使用非 root 用户并安装 Noto CJK 字体，产物和数据库分别持久化，MySQL 不映射公网端口。

反向代理到应用时保持同站 `Host`，HTTPS 终止代理按实际受信任网络配置转发头，SSE 路径关闭代理缓冲并允许长连接。默认只监听本机地址，容器通过 `SERVER_ADDRESS=0.0.0.0` 监听容器网络。健康检查 `/actuator/health`；仅开放 health，不公开管理配置或密钥。

根据用户要求选用 Spring Boot 3.x；[3.5.16 为该分支最后的 OSS 发布](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/)，后续生产维护需安排商业支持或 4.x 升级。

## 业务流程与恢复

```text
上传净化 → 事务准入与额度预留 → 数据库公平调度
→ 用户隔离的 SHA-256 分析缓存 → 分类策略与五份提示词
→ 有界并发生成 → 珠宝镜像像素合成 → 视觉一致性和本地近重复检查
→ 仅重试失败面板 → 中文长图和六图 ZIP → 事务结算
```

- 队列任务持久化；状态为 queued / running / completed / failed / cancelled。仅排队可取消，失败后显式恢复，不在服务重启后盲目重放模型请求。
- 准入锁控制队列容量，用户行锁保护额度；按用户进行中任务数和最近派发时间调度。同用户 FIFO，避免单个用户连续占满待派发队列。
- 每次派发有唯一执行租约，10秒心跳，90秒过期检测；总执行时长受限。发布文件、成功结算均校验租约，旧执行者不能覆盖新执行者的最终图片或再次扣费。
- 上传前限制文件大小，解码前限制4000万像素；校正 EXIF 朝向、去除元数据、长边缩至2048像素，单进程同时处理两次图片净化。支持 JPEG、PNG、WebP，可选 detail 和珠宝 style 参考图。
- 模型调用受公平 Semaphore 限制，超时及 429/5xx 执行有界指数退避与抖动，尊重有限 Retry-After，连续暂时失败触发30秒熔断。4xx 不盲目重试，不记录供应商敏感响应。
- 分析结构及两行中文文案经过校验；五图使用分类策略和不同镜头约束。视觉质量阈值与 dHash/灰度差共同把关，仅重新生成被拒绝图片。
- 原子文件替换保留有效检查点。输入、策略、提示词、模型配置及图片内容摘要决定能否复用；失败恢复校验已有图片，已通过的完整质量检查可复用。
- 按充值批次 FIFO 扣费，金额使用整数分，每次用剩余金额除以剩余次数分摊，最后一次消化尾差；失败释放预留，成功才消耗余额。测试覆盖1000分分3次扣减为333/333/334分。
- 微信 Native/JSAPI 下单以订单号保证上游幂等，回调验签解密并核验商户、应用、金额和付款人；本地交易号唯一，重复通知不重复入账，每分钟查单补偿近期漏通知。

每个任务保存 `input.png`、可选参考图、`product-spec.json`、`display-plan.json`、`generation-manifest.json`、五份 prompts、质量检查记录、`panel-01.png` 至 `panel-05.png`、`product-long.png` 及 `product-images.zip`。运行中的 work 目录供临时渲染，成功后清理。数据库是状态与归属的唯一来源，历史读取不再扫描所有产物目录。

## 接口

用户接口由会话鉴权，管理员接口独立检查角色；写请求检查同站 Origin / Sec-Fetch-Site，并有进程内频率限制。异常返回 `detail / error_code / request_id`，请求日志输出编号、方法、状态及耗时。

| 方法与路径 | 说明 |
| --- | --- |
| `GET /api/auth/wechat/start`、`GET /api/auth/wechat/callback` | 微信 OAuth，校验一次性 state |
| `POST /api/auth/wechat/dev-login` | 仅开发环境，form openid |
| `GET /api/session`、`GET /api/account` | 余额、套餐、最近100条生成及消费/充值记录 |
| `POST /api/jobs` | multipart image，可选 detail/style；必须有 `Idempotency-Key` 请求头 |
| `GET /api/jobs/{id}`、`GET /api/jobs/{id}/events` | 状态查询及 SSE；每用户最多3个、全实例128个订阅 |
| `POST /api/jobs/{id}/cancel`、`POST /api/jobs/{id}/resume` | 取消排队及失败恢复 |
| `GET /api/jobs/{id}/images/{image}`、`GET /api/jobs/{id}/download` | 六图白名单及 ZIP，校验任务归属 |
| `POST /api/jobs/{id}/download-transfer` | 600秒 HMAC 签名下载交接 |
| `POST /api/payment/orders` | JSON package_id/payment_mode/authorization（从支付状态接口取得会话短期令牌）；`X-Payment-Request-Id` 保证本地下单幂等 |
| `POST /api/payment/notify` | 微信签名通知，验签解密后入账 |
| `GET /admin/api/users`、`/jobs`、`/payments` | 分页管理查询，page_size 最大100 |

幂等请求号只能用于同一输入或同一套餐/支付方式，冲突返回409。前端上传请求生成 UUID；调用方网络超时重试时必须复用原请求号，创建新请求号表示新的业务请求。

## 历史数据导入

停止旧服务写入并备份数据库/图片，使用显式参数导入到新 Java 库。原 SQLite/MySQL 仅执行 SELECT，旧会话不迁移。历史已完成任务识别旧 `jewelry-long.png` 并重建六图 ZIP，进行中任务转为可恢复失败状态，保留已结算标记避免二次扣费。重复导入不会覆盖现有 Java 账户余额，也不会重复插入订单/任务。

```bash
java -jar target/product-visual-generator-1.0.0.jar --app.legacy-url=jdbc:sqlite:var/app.db --app.legacy-outputs=outputs
```

MySQL 来源使用 `--app.legacy-url=jdbc:mysql://host:3306/old_db`，凭据通过 `APP_LEGACY_USER / APP_LEGACY_PASSWORD` 注入。目标库仍使用正常 DB_URL 配置。确认导入完成后移除 legacy 参数再正常启动。SQLite 驱动只服务这次迁移，Java 正常运行不依赖旧库。

## 验证

```bash
sh mvnw verify
```

JUnit 测试覆盖真实 Java 工作流、六图 ZIP 解码、用户隔离、管理员权限、同站检查、参数校验、并发预留、重复回调、FIFO 尾差、过期租约、失败释放与缺失面板恢复；本地 HTTP stub 验证视觉分析 JSON、multipart 图片编辑、并发上限、429重试和永久错误处理；临时 RSA/AES 密钥验证支付通知验签解密及篡改拒绝。

本地构建和17项测试已通过。真实供应商图片质量、微信 OAuth/商户扣款需有效外部服务凭据才能验收，离线测试不代表生产效果或容量指标。

## 目录

```text
.
├── pom.xml / mvnw / mvnw.cmd / .mvn/wrapper/
├── Dockerfile / compose.yml / .env.example
├── src/main/java/com/productvisual/
│   ├── VisualApplication.java
│   ├── account/     # 余额、预留与批次结算
│   ├── ai/          # 视觉/图片协议、限流与重试
│   ├── common/      # 业务异常与统一响应
│   ├── config/      # 配置校验、CLI、旧数据导入
│   ├── job/         # 任务状态机、准入、调度与恢复
│   ├── payment/     # 微信支付与事务入账
│   ├── security/    # 会话检查、同站保护、下载签名
│   ├── web/         # 用户及管理员 Controller
│   └── workflow/    # 商品约束、策略、图像与打包
├── src/main/resources/
│   ├── application.yml / application-prod.yml
│   ├── db/migration/V1__initial_schema.sql
│   ├── catalog/     # 原商品分类、策略与套餐
│   └── static/      # 原前端及 Java 兼容改动
└── src/test/        # Java 测试、测试配置和示例商品图
```

`target/` 是忽略提交的构建及测试产物；`.agents/`、`.codex/` 为工作区元数据。保留的 `cert/`、`outputs/`、`var/` 属于业务数据，不是双技术栈。
