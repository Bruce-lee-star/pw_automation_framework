---
id: DOC-INDEX-0001
title: 文档总索引
type: index
status: active
owner: team-automation
created: 2026-10-22
updated: 2026-12-04
applies_to: repo
tags: [index]
supersedes: []
superseded_by: null
---

# 文档总索引

> 本仓库所有文档的唯一入口。找不到想看的文档时，先查这里；**这里没有，说明该文档尚未写**。
>
> 新增文档**必须**在此登记——登记本身就是一条规则，漏登记等于「没人找得到」。
> 表中只列**已存在且链接可达**的文件；相对链接由 `pw check` 的文档检查校验，死链即失败。

## 按意图查找

| 你想做的事 | 去哪看 |
|---|---|
| 第一次跑通这个框架 | [快速开始（根 README）](../README.md#快速开始) |
| 逐条命令、配置键、API 用法 | [使用指南](usage/index.html) |
| 了解某个模块能做什么、边界在哪 | [模块文档](#模块文档) |
| 理解一个机制怎么运作、为什么这样设计 | [架构与技术方案](#架构与技术方案) |
| 了解 Agent 驱动的设计 | [Agent 驱动设计](#agent-驱动设计) |
| 看历史评审结论与遗留问题 | [历史评审](#历史评审) |
| 查 `pw` 命令行入口与退出码 | `pw.cmd help` / `./pw help`（框架仓与业务仓通用） |
| 看版本变更 | [CHANGELOG](../CHANGELOG.md) |
| 参与贡献、报告安全问题 | [CONTRIBUTING](../CONTRIBUTING.md) · [SECURITY](../SECURITY.md) |

## 快速开始

- **[根 README](../README.md)** —— 技术栈版本、模块拓扑、构建与运行、配置体系、安全基线。
- **[使用指南（单页 HTML）](usage/index.html)** —— 14 个主题（写用例、页面对象、Route、配置、报告、安全基线），含可复制的代码块。MCP 桥与业务仓接入不在本篇。

## 模块文档

| 模块 | 说明文档 |
|---|---|
| `pw-core` | [pw-core/README.md](../pw-core/README.md) |
| `pw-web-ui` | [pw-web-ui/README.md](../pw-web-ui/README.md) |
| `pw-api-core` | [pw-api-core/README.md](../pw-api-core/README.md) |
| `pw-route` | [pw-route/README.md](../pw-route/README.md) |
| `pw-codegen` | [pw-codegen/README.md](../pw-codegen/README.md) |
| `pw-reports` | [pw-reports/README.md](../pw-reports/README.md) |
| `pw-cli` | [pw-cli/README.md](../pw-cli/README.md) |

## 架构与技术方案

| 文档 | 主题 |
|---|---|
| [Java Playwright 1.62 网络 API 分层使用指南](architecture/Java-Playwright-1.62-网络API分层指南.md) | 请求时序 × API 分层、线程铁律；含 1.62→1.65 差异与升级影响 |
| [Playwright 导航对全量 API 监控的影响与生命周期设计](architecture/Playwright导航对全量API监控的影响与生命周期设计.md) | 导航事件与监控 |
| [Playwright 全量 API 监控与 waitForCondition 方案](architecture/Playwright全量API监控与waitForCondition方案.md) | 监控与条件等待 |
| [Playwright Monitor / Mock / Delay / Modify 修复方案](architecture/Playwright_Monitor_Mock_Delay_Modify_修复方案.md) | 路由拦截能力修复 |
| [SSO 并发与会话隔离设计](architecture/SSO并发与会话隔离设计.md) | 并发与会话 |
| [后台 API 重放准入规则](architecture/后台API重放准入规则.md) | 重放准入 |
| [自建 Serenity 兼容报告方案](architecture/自建Serenity兼容报告方案.md) | 报告实现方案 |
| [需求到测试设计、Jira 同步与历史管理方案](architecture/需求到测试设计及Jira同步平台化方案.md) | 测试设计评审、Excel、Jira 回写与平台化版本历史 |
| [CDP 捕获层改造方案](architecture/CDP捕获层改造方案.md) | CDP 采集层 |
| [AI 录制与独立 Inspector 窗口方案](architecture/AI录制与独立Inspector窗口方案.md) | 录制 / Inspector |
| [Codegen Inspector 技术方案与实施步骤](architecture/Codegen_Inspector_技术方案与实施步骤.md) | codegen 拾取器 |

## Agent 驱动设计

| 文档 | 主题 |
|---|---|
| [Agent 驱动设计（单页 HTML）](pw-agent-driver-design/pw-agent-driver-design.html) | 驱动架构、MCP 协议桥、治理与审计 |
| [Agent 驱动整改任务列表](pw-agent-driver-design/pw-agent-driver-整改任务列表.md) | 分阶段任务与状态 |

## 历史评审

| 文档 | 主题 |
|---|---|
| [代码逻辑评审（DEV-V5）](code-logic-review-DEV-V5.md) | 逻辑缺陷与修复建议 |
| [企业级方案评审（DEV-V5）](framework-review-enterprise-DEV-V5.md) | 企业级差距与路线 |

> 历史评审反映的是当时的判断，保留原文不改写；当前行为以代码与使用指南为准。

## 维护本文档

- 新增/删除/改名文档时，**同一次提交**更新本索引；
- `status: deprecated` 的文档保留在表中但标注「已废弃」；
- 相对链接由 `pw check`（文档检查阶段）校验，出现死链即判失败；
- 未建立的文档目录（如 `reference/`、`adr/`、`howto/`、`runbook/`）**不在本索引登记**——登记一个不存在的路径等于制造死链。
