# 财报速递 · NewsAnalysis

基于 Android 和 FastAPI 的财经资讯与基金分析工具。项目从新闻、公告和基金基础数据出发，逐步实现可解释、可回测的基金投资决策辅助，长期扩展为个人 AI 投研助手。

| 版本 | 功能进度 | 获取方式 |
| --- | --- | --- |
| [v0.9.1 预发布版](https://github.com/AjeiW/newsanalysis/releases/tag/v0.9.1)（APK 版本 `0.9.1-dev`） | 交易流水、剩余持仓、卖出盈亏、支付宝独立记账及应用内更新，配套后端 0.8.1 | GitHub APK、服务器应用内更新或从源码构建 |
| `0.9.0-dev` | 应用内更新已在试运行服务器上线，兼容后端 0.8.0 | 首次手动覆盖安装，后续在设置页检查更新 |
| `0.8.0-dev` | 交易流水、剩余持仓与卖出盈亏，需后端 0.8.0 | 从当前源码构建 |
| `0.7.0-dev` | 基金分析、回测、个人持仓与证据解读，新增 HTTPS 服务器接入、邮箱登录、服务状态检查和自适应布局 | 历史试运行版 |
| [v0.2.0 预发布版](https://github.com/AjeiW/newsanalysis/releases/tag/v0.2.0) | 基金基础数据、交易条件核对和费用试算 | 下载历史预发布 APK |

当前已进入服务器试运行阶段，后端版本为 `0.8.1`，使用 HTTPS 与 PostgreSQL。服务器版 APK 通过实际邮箱验证码登录，日常使用无需启动电脑上的本地后端或配置 ADB reverse。请使用与后端兼容的 Android 客户端。

服务器与 GitHub v0.9.1 预发布版提供相同的 0.9.1-dev APK。历史 v0.1.0、v0.2.0 GitHub Release 可用于对应版本的本地联调。具体测试与验收范围见下文。

## 当前功能

- 财经资讯采集、分类、过滤、事件去重、自选筛选及重要性评分。
- 公告 PDF 下载与逐页解析、本地 OCR、原件核对、失败重试及数据源状态查看。
- 基金名称、代码及拼音首字母搜索，支持首批国内场外股票、混合、股票指数基金和普通境内股票 ETF。
- 基金档案、历史净值曲线、累计净值、日涨跌明细、基金经理、业绩基准、费率及自选基金。
- 基金详情可查看 20、60、120、240 个交易日的收益、最大回撤、年化波动率及指数对照。场外基金另有季报重仓股、行业配置、经理和规模变化。ETF 提供日 K 线、成交量、成交额、前复权均线及同日收盘折溢价。
- 基金详情页可核对天天基金场外申赎状态、起点、限额和预计确认日期，按金额或持有天数试算费用。普通境内股票 ETF 可核对竞价时段、份额和券商佣金。只做试算，不提交订单。
- “策略回测与模拟观察”对比双均线、动量和买入持有，展示扣费收益、最大回撤、换手率、成交记录及跳过原因。历史情景使用当前能查到的价格及假设成本，逐日观察只回放实际保存的决策快照。自选基金随所连接的后端持续记录。均不调用模型。
- 支付宝场外基金可单独记账。交易和撤回按渠道隔离，同一基金的总持仓汇总展示。原“其他渠道”记录保持不变，避免重复录入。支付宝的费率、限额、开放状态和确认时间待核实，不自动同步或下单。
- 从基金详情选择“记交易”，按确认顺序录入买卖或从现有持仓开始。在“基金 → 我的持仓”查看交易流水、已实现卖出盈亏、撤回最近有效记录、查看剩余批次、估算浮盈亏和赎回费、设置用款计划与个人风险上限。同一笔交易重复提交不会重复记账，撤回按基金和渠道处理。“评估并保存”检查单基金占比、现金缺口、披露持仓重叠、行业权重和收益相关性，保留评估时的数据快照、风险依据及失效时间，支持查看与删除历史记录。个人数据与评估快照存入当前后端，按账号隔离。
- 在评估快照、收益风险、季度持仓、回测和公告中选择“AI 解读与提问”，核对编号材料、来源、OCR 和截断状态后确认发送。公告支持选择单页或单个正文段。个人风险摘要需要每次主动勾选，完整持仓、金额和批次不自动发送。自填问题也会发送。回复进行编号、原文与数字校验，相同输入命中本机加密缓存时直接展示。
- 邮箱验证码登录、账号独立设置、每日资讯提醒、服务健康状态与登录故障提示。宽屏设备支持列表与详情并排显示，窄屏使用单栏布局。
- 用户自行配置 OpenAI 兼容的 HTTPS 服务地址、模型名称与 API Key，支持主动查询服务商的模型列表。密钥在 Android 本地加密保存，模型调用费用由用户自己的服务商账户承担。
- 应用内更新支持自动检查、设置页手动检查、下载暂停与续传。下载完成后核对 APK 摘要、包名、版本号及签名，用户确认后交由 Android 系统安装。

新闻与公告来源包括同花顺、新浪财经、巨潮资讯和东方财富。基金基础数据来自天天基金的公开数据。实际数据覆盖及接口状态会随来源变化，App 会显示部分采集和更新状态。

## 开发路线

| 阶段 | 进度 |
| --- | --- |
| 财经资讯、公告全文和数据源稳定性 | 已完成本地联调 |
| 基金基础数据与详情页 | 已完成本地联调 |
| 今日申购赎回及场内交易规则 | 首版已完成本地联调 |
| 净值趋势、ETF K 线与风险分析 | 首版已完成本地联调 |
| 策略回测及模拟观察 | 首版已完成本地联调，逐日样本待积累 |
| 用户持仓与个性化买卖建议 | 交易流水、分渠道记账、持仓与风险评估已实现，买卖方向仍待验证 |
| 基金 AI 解释与问答 | 已完成本地模拟模型联调，真实付费服务待验证 |
| 服务器部署与发布 | HTTPS、PostgreSQL、真实邮件、USB 真机登录和应用更新分发已通过相应试运行验收，完整升级流程与正式发布待完成 |

交易规则日历目前覆盖 2026 和 2027 年。未核实的年份、渠道和特殊交易条件会提示「待核实」。ETF 日线优先使用东方财富行情，主源不可用时可切换腾讯，备用源未提供成交额。净值与季报来自天天基金。场外基金支持部分沪港深股票、混合基金的档案、净值与持仓功能，特殊开放日或结算规则按具体品种核实。

当前开发重点是积累真实逐日观察样本、核验跨年交易日历和渠道条件，并在独立样本上验证候选策略。暂不提供盘中行情或个性化买卖方向。完整路线与验收记录见 [项目改造方案](docs/android/改造方案.md)。

## 技术栈

| 模块 | 技术 |
| --- | --- |
| Android | Kotlin、Jetpack Compose、JDK 17、Android SDK 35 |
| 服务端 | Python 3.11+、FastAPI、SQLAlchemy、Uvicorn、Nginx |
| 数据库 | SQLite（本地开发与隔离测试）、PostgreSQL（服务器试运行） |
| PDF / OCR | PDFium、RapidOCR（可选） |
| 消息通知 | Android JobScheduler、本地通知、可选 FCM |

## 运行与安装

### 1. 服务器版（当前日常使用方式）

首次安装可从 [v0.9.1 Releases](https://github.com/AjeiW/newsanalysis/releases/tag/v0.9.1) 下载服务器版 APK。已安装 0.9.0-dev 或更新的服务器版，可从 App 的“设置 → 检查更新”获取已发布的更新。旧版可使用保留数据的 USB 覆盖安装。具体更新、下载校验及签名要求见 [应用更新说明](docs/android/应用更新.md)。

在 Android 构建时明确指定当前 HTTPS 后端的服务根地址。客户端自动追加 `/api/v1`。项目本机的部署地址单独保存在已忽略的 `.runtime/api-base.txt`，新开发环境可将自己服务器的 HTTPS 地址写入该文件（包含部署路径）。

准备 JDK 17 和 Android SDK 35，从仓库根目录执行。先检查服务状态，确认返回 `service: brief`、`api: 1`、`status: ok`，随后构建服务器版 APK。

```powershell
$apiBase = (Get-Content -LiteralPath .runtime/api-base.txt -Raw).Trim().TrimEnd('/')
$health = Invoke-RestMethod "$apiBase/api/v1/health"
if ($health.service -ne 'brief' -or $health.api -ne 1 -or $health.status -ne 'ok') {
    throw "财报速递后端服务不可用"
}
Set-Location android-app
.\gradlew.bat "-PapiBase=$apiBase" :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

生成的安装包位于 `android-app/app/build/outputs/apk/debug/app-debug.apk`。安装前核对 APK 内实际打包的服务器地址。

回到仓库根目录，连接已授权 USB 调试的手机，确认设备序列号后保留数据覆盖安装。

```powershell
$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
& $adb devices -l
& $adb -s "<设备序列号>" install -r ".\android-app\app\build\outputs\apk\debug\app-debug.apk"
```

启动 App 后填写实际邮箱并接收六位验证码。服务器版无需本机 Uvicorn、开发验证码或 ADB reverse。详细操作见 [手机测试指南](docs/android/手机测试指南.md)。

### 2. 本地开发与隔离联调（可选）

确需本地联调时，在 Windows PowerShell 中将工作目录切换到仓库根目录，建立 Python 虚拟环境。

```powershell
python -m venv .venv
& .\.venv\Scripts\python.exe -m pip install -r backend/requirements.txt
& .\.venv\Scripts\python.exe -m pip install -r backend/requirements-ocr.txt
$env:BRIEF_DEV = "1"
& .\.venv\Scripts\python.exe -m uvicorn backend.main:create_app --factory --host 127.0.0.1 --port 8787
```

安装 OCR 依赖为可选步骤。默认数据库位于 `backend/brief.sqlite3`，隔离测试应通过 `DATABASE_URL` 指向独立数据库。开发模式的验证码输出在交互式后端终端，仅限本机开发。

后端运行后可访问 [API 文档](http://127.0.0.1:8787/docs)。

仅用于本地联调的 APK 构建可省略 `-PapiBase`。模拟器默认访问 `10.0.2.2:8787`，USB 真机使用 `127.0.0.1:8787` 配合 ADB reverse。历史 [Releases](https://github.com/AjeiW/newsanalysis/releases) 中的预发布 APK 应搭配同版本标签下的本地后端使用。

### 3. 自动化测试

从仓库根目录运行后端测试，测试使用临时文件或内存数据库。

```powershell
& .\.venv\Scripts\python.exe -m unittest discover -v -s backend -t .
& .\.venv\Scripts\python.exe -m unittest -v tools.test_updates
```

0.9.1-dev 已通过后端 77 项测试、Android 32 项单元测试、Lint 和 Debug 构建。应用更新发布脚本另有 2 项测试。服务器试运行已完成 PostgreSQL 隔离库验证、备份恢复、真实验证码邮件与 USB 真机登录验证。0.9.1-dev 的服务器更新包、USB 真机安装包与本机构建 SHA-256 一致。应用内完整升级及个人业务数据保留、支付宝真实账号记账和渠道规则数据源仍待实际验收。详见 [阶段验收记录](docs/android/改造方案.md)。

### 4. 应用更新发布

Nginx 在服务根路径下提供 `/api/v1/app/version` 版本清单和 APK 下载。项目的更新脚本支持版本递增、构建、签名及地址校验、上传与更新清单发布。部署地址、SSH 配置和签名校验信息保存在 Git 忽略的本地目录。部署人员按 [应用更新说明](docs/android/应用更新.md) 操作。

## 仓库结构

```text
android-app/    Kotlin Android 客户端
backend/        FastAPI 服务、数据采集、基金及公告处理
tools/          Android 应用更新构建、校验、发布及部署测试脚本
docs/android/   项目路线、开发与手机测试说明
AGENTS.md       项目开发指令
```

## 使用限制

本项目用于公开数据分析和本地联调。部分行情、公告与基金数据可能延迟或缺失，费用和确认日期为估算，实际受理与到账以基金公告及交易渠道为准。历史情景可能包含后来修订的历史价格，真实逐日样本仍需积累。风险评估提供数据整理、交易条件核对及约束检查，尚未形成经过长期验证的买卖动作阈值。

重要财务信息请核对原件及最新公告。服务器已进入试运行，持续跨日调度、服务器 OCR、FCM 云推送、真实付费模型服务、应用内完整升级和正式发布仍需继续验收。
