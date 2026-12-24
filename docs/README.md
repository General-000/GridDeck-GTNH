# GridDeck 文档中心

本目录按「**运维部署与排障** / **扩展开发 SPI** / **兼容矩阵与架构蓝图** / **实机截图** / **历史任务书归档**」分类整理，便于快速查阅。

---

## 1. 生产部署、安全排障与扩展开发（`v2.6.0`）

| 文档 | 说明 |
|---|---|
| [反向代理与公网部署指南](DEPLOYMENT_REVERSE_PROXY.md) | Nginx / Caddy / Cloudflare Tunnel 生产配置、`publicHosts` / `trustedProxyIps` / `secureCookie` / WebSocket 透传与永久严格隔离上线检查清单 |
| [故障排查手册](TROUBLESHOOTING.md) | 403 Host/Origin、纯服务端模式无主 AE 网络指派、反代 Cookie/真实 IP、离线 CSP 与个人 AI 代理、`SecretVault` Fail-Closed 恢复、Ollama SSRF 白名单等高频排障 |
| [第三方扩展开发 SPI 指南](EXTENSION_SPI.md) | `GridDeckExtension`、`META-INF/services`、`AccessMode`、`SessionQuery`、`canAccessNetwork`、`core.util.*` 共享工具、`verifyCoreBoundary` 桥接笼规则与零订阅休眠 |

---

## 2. 兼容矩阵与架构调研 (`docs/architecture/`)

| 文档 | 说明 |
|---|---|
| [GridDeck v2.6.0 实机兼容矩阵与反射桥自检记录](COMPATIBILITY_v2.6.md) | 纯原版 GTNH 2.9.0 + 14 个可选社区拓展模组的 20 条反射桥状态、`v2.6.0` 严格隔离兼容行为与升级自检指南 |
| [GridDeck v2.5.x 实机兼容矩阵（历史归档）](COMPATIBILITY_v2.5.md) | `v2.5.0` / `v2.5.1` 历史兼容对照记录（保留外部链接兼容） |
| [GridDeck 2.0 架构蓝图](architecture/GridDeck-2.0-%E6%9E%B6%E6%9E%84%E8%93%9D%E5%9B%BE.md) | 2.0 全站功能可行性评估与微内核扩展蓝图（含纯 GTNH 2.9.0 原版最终收敛说明） |
| [需求与技术方案 v1.4（定稿基线）](architecture/GridDeck-%E9%9C%80%E6%B1%82%E4%B8%8E%E6%8A%80%E6%9C%AF%E6%96%B9%E6%A1%88-v1.4.md) | 微内核平台架构、通信协议、安全治理与扩展隔离规范定稿 |
| [GTNH 多版本实况与可行性调研报告](architecture/GTNH%E5%A4%9A%E7%89%88%E6%9C%AC%E5%AE%9E%E5%86%B5%E4%B8%8EGridDeck%E5%8F%AF%E8%A1%8C%E6%80%A7%E8%B0%83%E7%A0%94%E6%8A%A5%E5%91%8A.md) | GTNH 2.9.0+ 核心模组 API 实测与兼容性边界记录 |

---

## 3. 实机界面截图 (`docs/images/`)

- [`rts-sandbox.png`](images/rts-sandbox.png) — 3D RTS 基地指挥沙盘与履带载具直控
- [`ai-commander.png`](images/ai-commander.png) — GridDeck AI 工业指挥官与跨扩展工具追踪
- [`questbook.png`](images/questbook.png) — BetterQuesting 三栏交互式 SVG 任务路线图
- [`alerts-center.png`](images/alerts-center.png) — 实时多通道告警中心与规则引擎

---

## 4. 历史实施任务书归档 (`docs/archive/specs/`)

### GridDeck 2.0（Wave 1 ~ Wave 5）
- [Wave 1：平台底座 2.0、UI 2.0 与 9 项运维诊断中心](archive/specs/v2/GridDeck-Wave1-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md)
- [Wave 2：`ext.gt` 电力/全局机器/链接扫描器与 `ext.ae` 终极强化](archive/specs/v2/GridDeck-Wave2-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md)
- [Wave 3：`ext.recipe` 配方库、`ext.quest` 任务书、`ext.planner` 与 `ext.monitor`](archive/specs/v2/GridDeck-Wave3-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md)
- [Wave 4：`ext.social` 双向聊天/截图共享与 `ext.alerts` 多通道告警引擎](archive/specs/v2/GridDeck-Wave4-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md)
- [Wave 5：`ext.ai` 多模型 AI 指挥官、确认制工具流与离线 PWA](archive/specs/v2/GridDeck-Wave5-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md)

### GridDeck 1.0 早期基座与核心扩展（P0 / AE / RTS / VEH）
- [P0：Core 微内核平台底座](archive/specs/v1/GridDeck-Core-P0-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md)
- [AE-1 只读终端](archive/specs/v1/GridDeck-Ext-AE-1-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md) · [AE-2 合成与接口](archive/specs/v1/GridDeck-Ext-AE-2-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md) · [AE-3 网页合成与样板终端](archive/specs/v1/GridDeck-Ext-AE-3-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md)
- [RTS-1 只读 3D 沙盘](archive/specs/v1/GridDeck-Ext-RTS-1-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md) · [RTS-2 工厂调度与战争迷雾](archive/specs/v1/GridDeck-Ext-RTS-2-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md)
- [VEH-1 飞行无人机编队](archive/specs/v1/GridDeck-Ext-VEH-1-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md) · [VEH-2 陆地履带车与网页直控](archive/specs/v1/GridDeck-Ext-VEH-2-%E4%BB%BB%E5%8A%A1%E4%B9%A6.md)
