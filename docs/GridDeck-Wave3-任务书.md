# GridDeck 2.0 · Wave 3 任务书（纯 GTNH 2.9.0 原版：配方库 IndexedDB + BetterQuesting 任务书 + 计划器 + 遥测监视器绑定）

> **目标版本**：`v2.0.0-alpha.3` · **严格限定**：纯 GTNH 2.9.0 官方原版模组（`GT5-Unofficial` `RecipeMap.ALL_RECIPE_MAPS`、`CraftingManager`/`FurnaceRecipes`、`BetterQuesting 3.8.92`、`Applied-Energistics-2`），零额外第三方 Mod 适配，零 Mixin，`verifyCoreBoundary` 100% 通过。

## 1. 模块与并行分工
1. **`ext.recipe` (`com.general000.griddeck.ext.recipe.*`)**：服务端分块配方索引（GT5U 全量 `RecipeMap.ALL_RECIPE_MAPS` + 原版工作台/熔炼）落盘 `config/griddeck/ext/recipe/chunks/`，浏览器按块同步至 **IndexedDB** 实现本地零延迟模糊/拼音搜索并一键导入三栏样板编辑器。
2. **`ext.quest` (`com.general000.griddeck.ext.quest.*`)**：全反射桥接 GTNH 2.9.0 原版 **BetterQuesting**（`QuestDatabase`/`QuestLineDatabase`/`PartyManager`），三栏任务书路线图、虚拟 Escrow 互斥锁 AE 物品/流体提交（支持链式前置提交与未消耗余量原子退回）、以及纯物品/多选一奖励一键「领取至 AE 网络」（先 `simulate_inject` 验容再入网）。
3. **`ext.planner` + `ext.monitor`**：独立生产计划器（持久化清单 + AE 实时库存缺口对比 + `planner.manage.v1`）与纯网页遥测监视器槽位绑定（支持数值/进度/折线/柱状/饼图/表格 6 种只读预览，每槽最多 240 点，0 客户端崩溃风险）。
4. **Web 2.0 独立懒加载页面**：`RecipesPanel` (`recipeDb.ts`)、`QuestbookPanel`、`PlannerPanel`、`MonitorBindingPanel`。
