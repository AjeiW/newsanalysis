# 财报速递 · NewsAnalysis

基于 Android 和 FastAPI 的财经资讯与基金分析工具。项目从新闻、公告和基金基础数据出发，逐步实现可解释、可回测的基金投资决策辅助，长期扩展为个人 AI 投研助手。

**当前版本为 v0.1.0 预发布版**，用于本地开发和体验。可在 [GitHub Releases](https://github.com/AjeiW/newsanalysis/releases) 下载调试 APK，安装后需连接本地后端服务。

## 当前功能

- 财经资讯采集、分类、过滤、事件去重、自选筛选及重要性评分。
- 公告 PDF 下载与逐页解析、本地 OCR、原件核对、失败重试及数据源状态查看。
- 基金名称、代码及拼音首字母搜索，支持首批国内场外股票、混合、股票指数基金和普通境内股票 ETF。
- 基金档案、历史净值曲线、累计净值、日涨跌明细、基金经理、业绩基准、费率及自选基金。
- 邮箱验证码登录、账号独立设置、每日资讯提醒，以及用户主动触发的 AI 新闻解读。
- 用户自行配置 OpenAI 兼容的 HTTPS 服务地址、模型名称与 API Key。密钥在 Android 本地加密保存，模型调用费用由用户自己的服务商账户承担。

新闻与公告来源包括同花顺、新浪财经、巨潮资讯和东方财富。基金基础数据来自天天基金的公开数据。实际数据覆盖及接口状态会随来源变化，App 会显示部分采集和更新状态。

## 开发路线

| 阶段 | 进度 |
| --- | --- |
| 财经资讯、公告全文和数据源稳定性 | 已完成本地联调 |
| 基金基础数据与详情页 | 已完成本地联调 |
| 今日申购赎回及场内交易规则 | 待开发 |
| 净值趋势、ETF K 线与风险分析 | 待开发 |
| 策略回测及模拟观察 | 待开发 |
| 用户持仓与个性化买卖建议 | 待开发 |
| 基金 AI 解释与问答 | 待开发 |
| 正式部署与发布 | 待完成 |

当前版本的 ETF 详情展示基金净值曲线。场内实时成交行情和 K 线、交易资格判断、个性化买卖建议尚未上线。完整路线与验收记录见 [项目改造方案](docs/android/改造方案.md)。

## 技术栈

| 模块 | 技术 |
| --- | --- |
| Android | Kotlin、Jetpack Compose、JDK 17、Android SDK 35 |
| 服务端 | Python 3.11+、FastAPI、SQLAlchemy、Uvicorn |
| 数据库 | SQLite（默认开发库），支持配置 PostgreSQL |
| PDF / OCR | PDFium、RapidOCR（可选） |
| 消息通知 | Android JobScheduler、本地通知、可选 FCM |

## 本地运行

### 1. 启动后端

在 Windows PowerShell 中将工作目录切换到仓库根目录，建立 Python 虚拟环境。

```powershell
python -m venv .venv
& .\.venv\Scripts\python.exe -m pip install -r backend/requirements.txt
& .\.venv\Scripts\python.exe -m pip install -r backend/requirements-ocr.txt
$env:BRIEF_DEV = "1"
& .\.venv\Scripts\python.exe -m uvicorn backend.main:create_app --factory --host 127.0.0.1 --port 8787
```

OCR 依赖可按需安装。默认数据库位于 `backend/brief.sqlite3`，可通过 `DATABASE_URL` 设置其他数据库。开发模式的邮箱验证码输出在后端终端，仅限本机开发。

后端运行后可访问 [API 文档](http://127.0.0.1:8787/docs)。

### 2. 安装 Android 调试版

在 [Releases](https://github.com/AjeiW/newsanalysis/releases/tag/v0.1.0) 下载 APK。

- Android 模拟器默认通过 `10.0.2.2:8787` 访问同一电脑上的后端。
- USB 真机需要开启 USB 调试并授权 ADB。保持后端运行，在电脑执行下列命令。

```powershell
$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
& $adb devices
& $adb reverse tcp:8787 tcp:8787
& $adb install -r "<下载的 APK 路径>"
```

启动 App，填写测试邮箱，从后端终端读取验证码并登录。更详细的连接与调试说明见 [手机测试指南](docs/android/手机测试指南.md)。

### 3. 从源码构建

准备 JDK 17 和 Android SDK 35，在仓库根目录执行。

```powershell
Set-Location android-app
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

生成的安装包位于 `android-app/app/build/outputs/apk/debug/app-debug.apk`。如后端已部署在 HTTPS 域名，可在构建时用 `-PapiBase=https://你的服务域名` 指定地址。

从仓库根目录运行后端测试。

```powershell
& .\.venv\Scripts\python.exe -m unittest discover -v -s backend -t .
```

## 仓库结构

```text
android-app/    Kotlin Android 客户端
backend/        FastAPI 服务、数据采集、基金及公告处理
docs/android/   项目路线、开发与手机测试说明
AGENTS.md       项目开发指令
```

## 使用限制

本预发布版用于公开数据分析和本地联调。部分行情、公告与基金数据可能延迟或缺失，交易规则和投资建议引擎仍在开发。重要财务信息请核对原件及最新公告。正式后端部署、邮件服务、FCM 云推送与 PostgreSQL 环境需分别完成验收。
