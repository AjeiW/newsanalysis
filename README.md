# 财报速递 · NewsAnalysis

基于 Android 和 FastAPI 的财经资讯与基金分析工具。项目从新闻、公告和基金基础数据出发，逐步实现可解释、可回测的基金投资决策辅助，长期扩展为个人 AI 投研助手。

首页支持自定义模块，快讯及“仅自选”位于底部“新闻”。

| 版本 | 功能进度 | 获取方式 |
| --- | --- | --- |
| `0.9.16-dev` | 长按基金或 ETF 卡片删除持仓，长按自选股票移除关注，操作前弹窗确认 | USB 真机已安装，配套后端 0.8.7 |
| `0.9.15-dev` | 最新净值汇总、待更新清单、返回前台自动刷新、独立收益页和按日排序的基金明细 | USB 真机已安装，配套后端 0.8.6（含逐日明细补丁） |
| `0.9.14-dev` | 人民币场外 QDII 自动更新、净值日收益和历史回填 | 应用内更新，配套后端 0.8.5 |
| `0.9.13-dev` | 中短债净值估算、部分持仓收益与缺价提示 | 历史试运行版，配套后端 0.8.4 |
| `0.9.12-dev` | 基金E账户支持腾安独立记账，普通货币、中短债和海外股票指数新增仅记账模式 | 历史试运行版，配套后端 0.8.3 |
| `0.9.11-dev` | 修复基金E账户销售机构简称和表尾识别，腾安基金仅预览 | 本地调试版，兼容后端 0.8.2 |
| `0.9.10-dev` | 自定义首页、新闻独立导航、组合收益曲线和基金 E 账户 Excel 导入试验，配套后端 0.8.2 | 历史试运行版 |
| `0.9.9-dev` | 基金E账户 Excel 导入试验、只读演示和按渠道对账。导入兼容后端 0.8.1 | 历史试运行版 |
| `0.9.8-dev` | 我的持仓展示组合当日收益、累计收益和可选日期的历史曲线，配套后端 0.8.2 | 历史试运行版 |
| `0.9.6-dev` | 五栏底部导航，股票自选可批量添加、去重及逐条移除，兼容后端 0.8.1 | 历史试运行版 |
| `0.9.5-dev` | 财报图标、黄黑白主题、四栏底部导航与系统深色模式，兼容后端 0.8.1 | 历史试运行版 |
| [v0.9.1 预发布版](https://github.com/AjeiW/newsanalysis/releases/tag/v0.9.1)（APK 版本 `0.9.1-dev`） | 交易流水、剩余持仓、卖出盈亏、支付宝独立记账及应用内更新，配套后端 0.8.1 | GitHub APK |
| `0.9.0-dev` | 应用内更新已在试运行服务器上线，兼容后端 0.8.0 | 首次手动覆盖安装，后续在设置页检查更新 |
| `0.8.0-dev` | 交易流水、剩余持仓与卖出盈亏，需后端 0.8.0 | 从当前源码构建 |
| `0.7.0-dev` | 基金分析、回测、个人持仓与证据解读，新增 HTTPS 服务器接入、邮箱登录、服务状态检查和自适应布局 | 历史试运行版 |
| [v0.2.0 预发布版](https://github.com/AjeiW/newsanalysis/releases/tag/v0.2.0) | 基金基础数据、交易条件核对和费用试算 | 下载历史预发布 APK |

当前已进入服务器试运行阶段，后端版本为 `0.8.7`，使用 HTTPS 与 PostgreSQL。服务器版 APK 通过实际邮箱验证码登录，日常使用无需启动电脑上的本地后端或配置 ADB reverse。请使用与后端兼容的 Android 客户端。

根据最近一次发布验收记录，服务器已发布 0.9.14-dev（versionCode 23），公网下载包与本地构建的 SHA-256 一致，USB 真机已升级至 0.9.16-dev（版本码 25）。新版在“我的”中检查更新，0.9.0-dev 至 0.9.4-dev 仍从“设置”进入。GitHub v0.9.1 预发布包仍为 0.9.1-dev。历史 v0.1.0、v0.2.0 GitHub Release 可用于对应版本的本地联调。具体测试与验收范围见下文。

## 当前功能

| 功能 | 简述 |
| --- | --- |
| [首页与自选](docs/android/功能详情.md#首页与自选) | 自定义首页、股票与基金自选 |
| [财经资讯与公告](docs/android/功能详情.md#财经资讯与公告) | 财经快讯、公告全文、PDF 与 OCR |
| [基金分析](docs/android/功能详情.md#基金分析) | 基金档案、净值、ETF 行情与风险指标 |
| [交易规则](docs/android/功能详情.md#交易规则) | 申赎条件、交易时段与费用试算 |
| [策略回测](docs/android/功能详情.md#策略回测) | 候选策略、历史回测与模拟观察 |
| [持仓与记账](docs/android/功能详情.md#持仓与记账) | 分渠道交易流水、持仓管理与风险评估 |
| [持仓估值与收益](docs/android/功能详情.md#持仓估值与收益) | 参考市值、每日收益、累计收益及收益月历 |
| [基金 E 账户导入](docs/android/功能详情.md#基金-e-账户导入) | Excel 本地读取、份额对账与期初持仓 |
| [AI 解读](docs/android/功能详情.md#ai-解读) | 自带模型，对公告、基金数据与评估结果提问 |
| [账号与应用更新](docs/android/功能详情.md#账号与应用更新) | 邮箱登录、提醒、适配与应用内更新 |

查看 [完整功能说明](docs/android/功能详情.md)。

## 开发路线

| 阶段 | 进度 |
| --- | --- |
| 财经资讯、公告全文和数据源稳定性 | 已完成本地联调 |
| 基金基础数据与详情页 | 已完成本地联调 |
| 今日申购赎回及场内交易规则 | 首版已完成本地联调 |
| 净值趋势、ETF K 线与风险分析 | 首版已完成本地联调 |
| 策略回测及模拟观察 | 首版已完成本地联调，逐日样本待积累 |
| 用户持仓与个性化买卖建议 | 交易流水、分渠道记账、基金 E 账户导入、持仓估值、收益与风险评估已实现，买卖方向仍待验证 |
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

首次安装可从 [v0.9.1 Releases](https://github.com/AjeiW/newsanalysis/releases/tag/v0.9.1) 下载服务器版 APK。已安装 0.9.0-dev 或更新的服务器版，可通过应用内更新升级。旧版可使用保留数据的 USB 覆盖安装。具体更新、下载校验及签名要求见 [应用更新说明](docs/android/应用更新.md)。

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

最新验收记录中，后端 0.8.7 通过 84 项隔离测试，Android 0.9.16-dev 通过 50 项单元测试、Lint 和 Debug 构建。服务备份及部署完成，USB 覆盖安装与本地 APK 的 SHA-256 一致。真机已验证长按删除弹窗和取消，实际删除在隔离库验证。独立收益页选日联动和排序切换仍待真机验收，应用内更新分发仍为 0.9.14-dev。

后端 0.8.2 通过隔离 SQLite 环境下的 79 项测试。Android 0.9.10-dev 通过 45 项单元测试、Lint 和 Debug 构建。隔离模拟器已验证首页模块选择、重启保留、新闻切换、深色模式、大字号及基金 E 账户虚构样本导入与对账。已验证公网版本清单、断点续传以及 USB 覆盖安装。真实账户跨日收益和渠道对账仍待核验。

0.9.6-dev 验收已通过 Android 35 项单元测试、Lint 和 Debug 构建。隔离模拟器验证股票自选批量去重、代码前导零、移除确认、深色模式及 200% 字号。USB 真机从 0.9.5-dev 覆盖安装至 0.9.6-dev，APK SHA-256 一致，真实账号自选操作待验收。

历史后端 0.8.1 已通过 77 项测试，0.9.1-dev 已通过 Android 32 项单元测试、Lint 和 Debug 构建。应用更新发布脚本另有 2 项测试。服务器试运行已完成 PostgreSQL 隔离库验证、备份恢复、真实验证码邮件与 USB 真机登录验证。0.9.1-dev 的服务器更新包、USB 真机安装包与本机构建 SHA-256 一致。应用内完整升级及个人业务数据保留、支付宝真实账号记账和渠道规则数据源仍待实际验收。详见 [阶段验收记录](docs/android/改造方案.md)。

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
