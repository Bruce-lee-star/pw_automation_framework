---
id: DOC-REPO-0003
title: 贡献指南
type: standard
status: active
owner: team-automation
created: 2026-12-04
updated: 2026-12-04
applies_to: repo
tags: [contributing, workflow]
supersedes: []
superseded_by: null
---

# 贡献指南

## 1. 环境

- JDK 21、Maven 3.9+
- Playwright 浏览器（首次需要联网拉一次）：
  `mvn exec:java -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install chromium"`

## 2. 首次构建

Windows：

```bat
install.cmd
```

它等价于 `mvn -o -am clean install -DskipTests -Dcve.gate.skip=true -Dcheckstyle.skip=true -Dspotbugs.skip=true`，
随后把运行时复制到 `~/.pw/lib`（`pw` / `pw.cmd` 与 IDE 桥脚本的 classpath，**不在 `target/` 下**，
`mvn clean` 不会删掉它），构件同时装进本地仓库
（`pw init` 生成的用例工程要靠它解析 `pw-web-ui`）。

POSIX 用 `./pw` 代替 `pw.cmd`，命令与退出码完全一致。

## 3. 改完代码怎么验

```bat
pw.cmd check
```

一条命令、一个退出码：`mvn -B verify`（Checkstyle / SpotBugs / 全部测试 / 覆盖率汇总）→ 各模块
`target/site/jacoco/jacoco.xml` → `docs` 与根 README 的相对链接。任一项失败退出 `3`。

只改某个模块时，先用最小范围跑通再全量：

```bat
mvn -o -B -pl pw-cli -am -Dtest='SomeContractTest' -Dsurefire.failIfNoSpecifiedTests=false test
```

> 没有 CI，所以「我这边是绿的」必须能复现：把 `pw check` 的退出码贴进评审意见，比口头结论有用。

## 4. 代码约定

- **分层不许反向依赖**：`pw-reports` / `pw-api-core` / `pw-route` → `pw-core`；`pw-web-ui` → `pw-core` + `pw-reports`；
  `pw-codegen` → `pw-web-ui`；`pw-cli` 只装配。ArchUnit 会拦住违规（如 `pw-codegen` 的 `ArchitectureTest`）。
- **注释写「为什么」，不写「做了什么」**：代码已经说了做什么；写下当初被否决的方案与踩过的坑，
  下一个人才不会把同一个坑再踩一遍。
- **退出码是契约**：`pw` 的 `0` 通过 / `1` 用法 / `2` 输入 / `3` 失败 / `4` 环境，改动即破坏性变更。
- **不制造假绿**：跳过要写明原因并记 `skipped`，读不到报告就说读不到，不允许折算成 `0%` / `0 失败`。
- **测试不许依赖墙钟**：用有界收敛等待 + 「场景是否成立」判定（`TestAwaits.retryScenario` 的
  `NOT_COVERED` 约定），不要用「跑够 N 毫秒就该发生」。
- **Javadoc 里不要出现 `*` 加 `/` 的相邻组合**（例如未转义的通配路径）：它会提前闭合注释，整个文件编译失败。

## 5. 文档

- `docs/README.md` 是文档总索引：**只登记已存在且链接可达的文件**。
- 新增/改名/删除文档时同步索引；`pw check` 会检查 `docs` 与根 README 的相对链接是否可达。
- 面向使用者的行为变化写进 `CHANGELOG.md` 的 `Unreleased`，内部重构不写（那是 git 历史的事）。

## 6. 提交

- 一个提交一件事，标题写清「改了什么」，正文写「为什么」以及被否决的替代方案。
- 提交前跑过 `pw check`；跑不过就不要提交，也不要用跳过开关把它变成绿。
- 不提交凭据：真实口令走配置加解密（使用指南 §12），`logs/`、`target/`、`.playwright*` 不入库。
