# 求解状态与宿主迁移

## 待办 · GTLCore 适配

本轮只迁移 CGSE 主线和仓库内调用方。GTLCore 的 `fix/cgse-0.5.4` 分支保留现有内置引擎。**下一次同步 CGSE 前先完成以下事项**。

- [ ] 更新 GTLCore 内置引擎、依赖声明和 API 版本检查，重新编译所有宿主调用方。新状态接口有源码与二进制破坏性变化。
- [ ] 迁移 AE 下单、实时进度、提交复核、重规划、失败提示及诊断。对已验证的方案按实际库存和依赖复核，对中止另报原因。取消、失效或宿主拒绝的订单禁止派发。
- [ ] 区分有补料预览、原库存无解证明、搜索中止、受限模型和可少做的部分交付。仅凭预览或受限视图不能判断原库存无解。
- [ ] 与宿主一起迁移适配测试。`GraphBudgetConfigTest` 仍在断言 `CraftingEngineRouter.fallbackLimits()` 的旧宿主配置。改用实际 FULL 与 ACYCLIC 尝试的计费记录验证。同步核对 AE Dump 新的结构化 status 字段及自动导出。
- [ ] 对照新旧存档、工厂持续生产、ME 发信器、缺失合成、JIT 恢复和 FULL/ACYCLIC 交接。检查宿主配置的预算与缓存统计。保留有方案后超限、已证明后超限、取消时已发布方案三类独立集成用例。

## 主线接口

这是未发布的破坏性 API 变更。一次读取以一份不可变的 `PlanningSnapshot` 为准。同步返回的 `GraphPlan.status()`、进度源 `updates().latest().status()`、异步 `submission.poll().status()` 以及各次尝试的记录均使用 `PlanningStatus`。示例见 [运行时说明](solver-runtime-review.md)。

| 维度 | 读取方式 | 语义 |
| --- | --- | --- |
| 生命周期 | `run()` | RUNNING 表示还能更新，FINISHED 表示这次运行结束 |
| 停止原因 | `stop()` | 运行中为 NONE。自然结束为 COMPLETED。超时、搜索、内存、图、排队、数量上限、语义不支持、取消、关闭和失败分别记录 |
| 方案 | `plan()` | NONE 无交付，FUNDED 原库存全量可交付，PARTIAL 原库存可少做，REFILL 和 SEED_REFILL 为补料与启动补料预览 |
| 原库存证明 | `proof()` | OPEN 未确定，FEASIBLE 已验证全量可交付，INFEASIBLE 已证明原请求数量在原库存下不可行。补料和种子最优性由各自的证书表达 |
| 模型 | `model()` | UNASSESSED 尚未判定，COMPLETE 完整输入，INCOMPLETE 缺失输入，RESTRICTED 受限视图。完整输入也可能搜索未尽 |

- `PlanningSnapshot.plan()` 返回可空的方案对象。读取 `status.plan()` 得到方案类别。仅有无解证明时也需读取状态。方案的 `amount()` 可能小于快照的 `requestedAmount()`。
- 已验证方案可以与 SEARCH_LIMIT 或 TIMEOUT 同时存在。收到方案时检查方案类别和宿主条件，展示停止原因时读取 stop。原订单无解也可以同时有少做方案或补料预览。仅在模型完整、证明覆盖原请求时设置 INFEASIBLE。受限域重算有自己的尝试记录。
- `poll()` 返回同一时点的状态和证据。显式取消或致命异常时句柄隐藏待交付方案。`join()` 保留正常的异常传播语义。对抛出的规划异常可用 `PlanningFailure.status(error)` 识别，无法识别的异常需继续处理。只读历史流可用于诊断，不能授权派发。
- 旧的结果枚举、进度包装、重复预算枚举和回退入口已删除。显式选择图域用 `GraphMode`。历史实验表中旧判定名按原样保留。不可直接替换旧宿主的 jar。

## 时间片与算法请求

调度器借给工作线程一次服务额度和墙钟时间片。游标在完整操作之后保存位置。外层策略轮转和工作线程让出是两个检查点。矩阵更新、投影和证书还原等内层操作按工作线程让出，避免每个系数都重新进入算法组合。线程迁移后沿用订单账户和搜索状态。一次大整数运算、数组分配、不可变副本、终止时已付费的元数据整理和独立同步回放仍可能跨过时间片，时间片为协作式软界限。

每个预算实例有独立的 `AlgorithmRequests`。请求可以指定一个 Provider，也可以由 Capability 按已启用的实现选择。复用同一个 Provider 实例表示共享同一输入和任务。工厂必须绑定稳定的模型及约束范围。输入变化后创建新实例，不能仅按算法名共享。请求得到的不可用结果不能充当无解证据。

父任务遇到尚未完成的依赖时登记等待并让出。调度器推进可运行叶子，工作线程也可通过 Slice 异步推进。一个游标同一时刻只有一个驱动者。等待环、跨订单请求和重复释放受检查。子任务使用父轮次的服务额度，独立上报统计，关闭最后一个读者且在途执行退出后释放。逐步迁移范围包括计数提案、流分配、符号输入修复、强制合成子证明和需求投影的残量分配。同步独立验证器及算法内部纯数值步骤仍可直接调用，不要求为每个原语生成子任务。

## 验证入口

在仓库的 Java 测试类路径上使用 `java -ea -cp <classes> org.cgse.core.<测试名>`。本次使用 JDK 17。

- `PlanningStatusTest`、`RequestReceiptMatrixTest`、`ProgressiveSubmissionTest` 检查可交付、补料、无解、部分交付、停止与关停的组合。
- `AlgorithmRequestTest` 检查共享、消融、等待环、取消回收、跨线程和嵌套公平性。
- `CooperativeWorkTest`、`ColdLpContinuationTest`、`IntegerLpLearningTest` 检查多个时间片下的累计计费、投影恢复、数学证据和输入变更。

## 本轮实测与交付边界

基线为 `3dbb37cb`。JDK 17，串行 GC，分层编译限制为第一级。每次只启动一个测试进程，限制在四个逻辑 CPU 内。仓库内的 `tests/benchmarks/packed_orders.py` 按清单顺序逐题运行并独立判题。将命令中的 `<classes>` 换成当前版本对应的生产和基准测试类路径。普通运行关闭外部期限，使用默认的 4096 work、2 ms 调度时间片。

```text
python tests/benchmarks/packed_orders.py --workers 1 --cp "<classes>" --work 400000 --mib 256 --ids tests/benchmarks/panels/v2-small.txt --judge
python tests/benchmarks/packed_orders.py --workers 4 --cp "<classes>" --work 400000 --mib 256 --ids tests/benchmarks/panels/v2-small.txt --judge
```

三次短跑取中位数。耗时为面板逐题 elapsed 之和，峰值为订单逻辑账户报告值。22 题在两版和两档并行度下逐题判定相同，13 可行、4 无解、5 未决。该样本只能评价所测路径。

| 线程 | 版本 | 总搜索 work | 面板耗时 | 最大记账字节 |
| --- | --- | ---: | ---: | ---: |
| 1 | 基线 | 3,750,534 | 2313 ms | 47,909,033 |
| 1 | 当前 | 3,745,585 | 2719 ms | 43,305,961 |
| 4 | 基线 | 3,750,550 | 2358 ms | 47,909,033 |
| 4 | 当前 | 3,745,786 | 2607 ms | 43,305,961 |

单线程耗时增加约 17.6%，四线程增加约 10.6%。诊断显示部分路径的调度次数增多。时间片响应收益不能直接推断为吞吐提升。

另用独立探针将单线程时间片改为 128 work 和 2 s，在归还时记录比额度多消耗的工作量，每超出 64 work 采一次栈。小面板记录的最大超额从 42,326 降至 857 work。六题 `v2-pricing.txt` 每题 420,000 work，最大超额从 53,579 降至 347，两版均为六题未决。剩余采样涉及 CountCdcl、CountScheduleTopology 和 CountDualTableau。未验证硬实时延迟上限。

本次为定向回归。259 个 Java 测试通过，最终的逆映射调整后另复跑 24 个相关测试。Python 判题、归档与基准测试共 27 个通过。运行 `assemble testClasses` 与边界检查通过。旧 0.5 ABI 检查按预期失败，既有契约基准未改动。完整回归、宿主编译和游戏内联调仍待安排。发布前须确定新的 API 兼容线并完成文首迁移。
