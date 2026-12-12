---
id: DOC-REPO-0004
title: 安全策略
type: standard
status: active
owner: team-automation
created: 2026-12-04
updated: 2026-12-04
applies_to: repo
tags: [security, disclosure]
supersedes: []
superseded_by: null
---

# 安全策略

## 1. 支持范围

| 版本 | 状态 |
|---|---|
| `1.0.x` | 接收安全修复 |
| `< 1.0` | 不再维护 |

## 2. 报告漏洞

**不要**用公开 issue、公开聊天或提交信息描述漏洞细节——那等于在修复前先把利用方式公开。

走团队内部安全渠道联系仓库 owner（见 `CODEOWNERS` 与各文件元数据头的 `owner`）。报告请包含：

- 受影响的模块与版本（`pw-core` / `pw-web-ui` / `pw-route` / `pw-agent-analysis` / `pw-mcp-runtime` / `pw-cli` …）；
- 复现步骤或最小复现工程（**不要**附带真实的账号、口令、内网地址）；
- 影响面：能否读到不该读的数据、能否绕过 MCP 治理审批、能否在目标机器执行命令；
- 如果已知修复思路，一并说明。

我们会先确认收到，再同步修复与披露计划。

## 3. 本仓库的安全边界

以下机制是**边界**，改动需要按「安全变更」评审，不能顺手改掉：

| 边界 | 位置 | 约束 |
|---|---|---|
| MCP 来源白名单 | `pw-mcp-runtime` 治理层、`pw setup --origin` | 只按白名单校验，不做「转义后放行」 |
| 写操作人工审批（HITL） | 治理策略引擎 + 一次性令牌 | 令牌只能用一次；审批被消费要进审计 |
| 浏览器工具治理 | `McpGovernanceConfig`、工具风险目录 | 高风险工具默认拒绝/需审批，不因缺少配置而放开 |
| 出站 URL 策略（桥 + 宿主双层） | `OutboundUrlPolicy`、`RouteTestBedHarness`、`RedirectValidationPolicy` | 桥校验入口参数与导航后最终落点；宿主 STRICT 逐请求阻断。WARN 模式与可插拔宿主是已知残余风险：桥只能事后发现并收口，不能撤回已发出的跳转请求 |
| 审计脱敏 | 审计 sink、日志脱敏 | 凭据、Cookie、Authorization 头不落明文 |
| 配置加解密 | 使用指南 §12 | 密文入库，明文只在运行时内存里出现 |
| 启动脚本写入 | `pw setup` | 写进 `.cmd` / `.sh` 的值走白名单，不拼接未校验内容 |

## 4. 已知的非目标

- 本仓库是**测试框架**，不是生产服务：它刻意允许用例访问目标系统、注入网络响应（`RouteDsl` 的
  mock / modify / delay）。这些能力被误用于生产环境不在本策略的防护范围内——请只在受控测试环境使用。
- 框架不替使用者保管凭据：`pw.conf` 里的真实口令应使用密文形式，明文会随工作区一起泄露。

## 5. 依赖漏洞

依赖 CVE 检查由 `-Psca` profile 驱动（OSV scanner，`cve.gate.skip=false` 时生效），
不是默认构建的一部分——它需要联网。升级依赖时请单独跑一次，并在 `CHANGELOG.md` 里记下结论。
